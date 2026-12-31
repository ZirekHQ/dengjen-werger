package werger.service;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.HandRule;
import werger.domain.PackEntry;
import werger.domain.PackRow;
import werger.ports.PackLock;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * Brings confirmed pack entries into eDeng through one pull request per language. Each run first settles the entries
 * against the file on the default branch, then proposes the pack if it differs from that file. A file that holds
 * anything Werger did not write is not changed. Beside a hand-written manifest Werger proposes the word file instead,
 * where a maintainer has created one; otherwise it closes its open pull request.
 */
public class PackPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(PackPublisher.class);
    // The code becomes part of a path and of a branch name.
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{3}");

    private final PackEntryRepo entries;
    private final HandRuleRepo handRules;
    private final PackTarget target;
    private final TransactionTemplate transactions;
    private final PackLock lock;

    public PackPublisher(
            PackEntryRepo entries,
            HandRuleRepo handRules,
            PackTarget target,
            TransactionTemplate transactions,
            PackLock lock) {
        this.entries = entries;
        this.handRules = handRules;
        this.target = target;
        this.transactions = transactions;
        this.lock = lock;
    }

    /**
     * Compares the pack of {@code language} with the file, settles what has landed, proposes the rest. One server at a
     * time does this for a language.
     */
    public Result<SourceError, PackPublication> publish(String language) {
        if (!LANGUAGE.matcher(language).matches()) {
            return Result.err(new SourceError.Rejected("a language code is three lowercase letters"));
        }
        return lock.holding(language, held -> publishLocked(language, held))
                .orElseGet(() -> Result.ok(new PackPublication.Busy()));
    }

    /**
     * Records which entries of {@code language} are in the file on the default branch, and proposes and closes nothing.
     * False when the file cannot be read, the lock stayed taken, the database failed, or an entry that changed during
     * the check was left for a later run.
     */
    public boolean recordLanded(String language) {
        if (!LANGUAGE.matcher(language).matches()) {
            return true;
        }
        try {
            return lock.holding(language, _ -> recordLocked(language)).orElse(false);
        } catch (DataAccessException | TransactionException e) {
            // The messages can carry SQL and stored values, so only the type is logged.
            LOG.warn(
                    "The pack of {} could not be checked: {}",
                    language,
                    e.getClass().getSimpleName());
            return false;
        }
    }

    /** As {@link HandCheck#holds}: whether a file a maintainer edited still holds {@code entry}. */
    public Optional<Boolean> heldByHand(PackEntry entry) {
        return new HandEdits(target, entries).holds(entry);
    }

    private boolean recordLocked(String language) {
        return settleFromMain(language)
                .fold(
                        error -> {
                            LOG.warn("The pack of {} could not be checked: {}", language, error);
                            return false;
                        },
                        Main::complete);
    }

    private Result<SourceError, PackPublication> publishLocked(String language, BooleanSupplier held) {
        return settleFromMain(language)
                .<Result<SourceError, PackPublication>>fold(Result::err, main -> proposeFrom(language, main, held));
    }

    private Result<SourceError, PackPublication> proposeFrom(String language, Main main, BooleanSupplier held) {
        return switch (main) {
            case Main.Foreign(String file) -> {
                recordLeftOut(language, Map.of());
                yield nothingToPropose(language, new PackPublication.Foreign(file), held);
            }
            case Main.Words found -> proposeWords(language, found.words(), found.rules(), held);
            case Main.Manifest manifest -> {
                handRules.clear(language);
                yield proposeChanges(language, manifest.file(), manifest.existing(), held);
            }
        };
    }

    /** What the default branch holds of a language, once the entries are settled against it. */
    private sealed interface Main {
        /** False when the settlement left something for a later run. */
        boolean complete();

        record Manifest(PackTarget.Snapshot file, Optional<ExistingPack> existing, boolean complete) implements Main {}

        record Words(PackTarget.Snapshot words, WordRules rules, boolean complete) implements Main {}

        /** Nothing was settled, because {@code file} holds what Werger did not write. */
        record Foreign(String file) implements Main {
            @Override
            public boolean complete() {
                return true;
            }
        }
    }

    private Result<SourceError, Main> settleFromMain(String language) {
        return target.current(language)
                .<Result<SourceError, Main>>fold(Result::err, current -> settleAgainst(language, current));
    }

    private Result<SourceError, Main> settleAgainst(String language, PackTarget.Snapshot snapshot) {
        List<PackRow> rows = entries.packRows(language);
        Optional<ExistingPack> existing =
                snapshot.content().flatMap(text -> ExistingPack.read(text, language, entriesOf(rows)));
        if (snapshot.content().isPresent() && existing.isEmpty()) {
            return settleBeside(language, snapshot);
        }
        Predicate<PackEntry> holds =
                entry -> existing.map(pack -> pack.holds(entry)).orElse(false);
        boolean complete = settle(language, rows, PackSettlement.Holding.naming(holds));
        return Result.ok(new Main.Manifest(snapshot, existing, complete));
    }

    private boolean settle(String language, List<PackRow> read, PackSettlement.Holding holding) {
        return Objects.requireNonNull(transactions.execute(status -> {
            PackSettlement.Settled settled = PackSettlement.settled(read, entries.lockRows(language), holding);
            settled.changes().forEach(entries::store);
            return settled.complete();
        }));
    }

    /** The manifest holds hand-written parts, so only the word file beside it may change. */
    private Result<SourceError, Main> settleBeside(String language, PackTarget.Snapshot manifest) {
        return target.beside(manifest, WordFile.NAME)
                .<Result<SourceError, Main>>fold(
                        Result::err, words -> Result.ok(settleWords(language, manifest, words)));
    }

    private Main settleWords(String language, PackTarget.Snapshot manifest, PackTarget.Snapshot words) {
        // Read after GitHub answered: a row reviewed during that call would be stale and left for a later run.
        List<PackRow> rows = entries.packRows(language);
        Optional<String> file = words.content();
        Optional<WordRules> rules = file.flatMap(_ -> manifest.content()).flatMap(WordRules::of);
        if (rules.isEmpty()) {
            return new Main.Foreign(manifest.path());
        }
        if (!WordFile.wrote(file.orElseThrow(), entriesOf(rows))) {
            return new Main.Foreign(words.path());
        }
        PackSettlement.Holding holding = WordFile.holding(file.orElseThrow(), rules.orElseThrow());
        return new Main.Words(words, rules.orElseThrow(), settle(language, rows, holding));
    }

    private Result<SourceError, PackPublication> proposeWords(
            String language, PackTarget.Snapshot words, WordRules rules, BooleanSupplier held) {
        return target.beside(words, HandList.NAME)
                .<Result<SourceError, PackPublication>>fold(
                        Result::err,
                        file -> proposeWords(language, words, rules, HandList.of(file.content(), rules), held));
    }

    private Result<SourceError, PackPublication> proposeWords(
            String language, PackTarget.Snapshot words, WordRules rules, HandList hand, BooleanSupplier held) {
        Listed listed = listHandRules(language, rules);
        HandList.Split split = hand.applied(listed.list(), rules);
        WordList list = split.list();
        recordLeftOut(language, leftOutOfWords(list, rules));
        if (words.content().equals(Optional.of(list.content()))) {
            return nothingToPropose(language, new PackPublication.UpToDate(), held);
        }
        String description = PackDescription.ofWords(
                split, listed.removals(), contributorsOf(language, list.written()), borrowedVoice(language, words));
        return send(language, words, list.content(), description, list.waiting(), held);
    }

    private static Map<UUID, UUID> leftOutOfWords(WordList list, WordRules rules) {
        List<PackEntry> ruled = list.ruled().stream().map(PackRow::entry).toList();
        return LeftOut.of(list.rows(), ruled, rules::takes, rules::key, WordFile::row);
    }

    private record Listed(WordList list, List<HandRule> removals) {}

    /** The word list of the stored entries, with the rules it cannot hold brought up to date from the same read. */
    private Listed listHandRules(String language, WordRules rules) {
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PackRow> stored = entries.packRows(language);
            WordList list = WordList.of(stored, rules);
            HandRules hand = HandRules.of(stored, list.ruled(), rules);
            hand.update(language, handRules);
            return new Listed(list, hand.removable(language, handRules));
        }));
    }

    private Result<SourceError, PackPublication> proposeChanges(
            String language, PackTarget.Snapshot snapshot, Optional<ExistingPack> existing, BooleanSupplier held) {
        List<PackRow> inPack = PackRows.inPack(entries.packRows(language));
        List<PackEntry> kept = PackFile.kept(entriesOf(inPack));
        recordLeftOut(language, leftOutOfManifest(inPack, kept));
        if (!PackFile.hasRule(kept)) {
            return nothingToPropose(language, new PackPublication.NoSpelling(), held);
        }
        Set<PackEntry> rendered = Set.copyOf(kept);
        List<PackRow> rows =
                inPack.stream().filter(row -> rendered.contains(row.entry())).toList();
        boolean unchanged =
                existing.map(pack -> upToDate(language, pack, kept, rows)).orElse(false);
        if (unchanged) {
            return nothingToPropose(language, new PackPublication.UpToDate(), held);
        }
        List<PackRow> dropped = inPack.stream()
                .filter(row -> !rendered.contains(row.entry()))
                .filter(row -> existing.map(pack -> pack.holds(row.entry())).orElse(false))
                .toList();
        return propose(language, snapshot, existing, rows, dropped, held);
    }

    private static Map<UUID, UUID> leftOutOfManifest(List<PackRow> inPack, List<PackEntry> kept) {
        PackInventory inventory = PackInventory.of(entriesOf(inPack));
        Function<PackEntry.Spelling, String> letters =
                spelling -> spelling.letters().toLowerCase(Locale.ROOT);
        return LeftOut.of(
                inPack,
                kept,
                spelling -> PackFile.keeps(inventory, spelling),
                letters,
                spelling -> letters.apply(spelling)
                        + spelling.sounds()
                        + spelling.exampleWritten()
                        + spelling.exampleSaid());
    }

    private void recordLeftOut(String language, Map<UUID, UUID> inFavor) {
        if (entries.leftOut(language).equals(inFavor)) {
            return;
        }
        transactions.executeWithoutResult(status -> {
            entries.lockRows(language);
            entries.storeLeftOut(language, inFavor);
        });
    }

    private boolean upToDate(String language, ExistingPack pack, List<PackEntry> kept, List<PackRow> rows) {
        return PackFile.render(language, kept, pack.header()).equals(pack.text())
                && namesEverySource(pack.header(), contributorsOf(language, rows));
    }

    /** True when the header's source already names every source of {@code people}, whatever its formatting. */
    private static boolean namesEverySource(PackFile.Header filed, List<Contributor> people) {
        return filed.withSource(sourcesOf(people)).equals(filed.withSource(List.of()));
    }

    /** Closes the open pull request, if any: this run proposes nothing, so its content no longer stands. */
    private Result<SourceError, PackPublication> nothingToPropose(
            String language, PackPublication outcome, BooleanSupplier held) {
        return target.withdraw(language, held)
                .<Result<SourceError, PackPublication>>fold(Result::err, _ -> Result.ok(outcome));
    }

    private Result<SourceError, PackPublication> propose(
            String language,
            PackTarget.Snapshot snapshot,
            Optional<ExistingPack> existing,
            List<PackRow> rows,
            List<PackRow> dropped,
            BooleanSupplier held) {
        List<Contributor> people = contributorsOf(language, rows);
        Optional<ExistingPack> versioned = existing.map(pack -> pack.versionedFor(entriesOf(rows)));
        String content = PackFile.render(language, entriesOf(rows), header(versioned, people));
        String description = PackDescription.of(rows, dropped, people, borrowedVoice(language, snapshot));
        List<UUID> waiting = rows.stream()
                .filter(row -> !row.state().landed())
                .map(row -> row.entry().id())
                .toList();
        return send(language, snapshot, content, description, waiting, held);
    }

    private Result<SourceError, PackPublication> send(
            String language,
            PackTarget.Snapshot file,
            String content,
            String description,
            List<UUID> waiting,
            BooleanSupplier held) {
        return target.propose(language, file, content, description, held)
                .<Result<SourceError, PackPublication>>fold(
                        Result::err, pullRequest -> Result.ok(new PackPublication.Proposed(pullRequest, waiting)));
    }

    /** An existing pack keeps its versions; only its source follows the people in it. */
    private static PackFile.Header header(Optional<ExistingPack> existing, List<Contributor> people) {
        List<String> sources = sourcesOf(people);
        return existing.map(pack -> pack.header().withSource(sources)).orElseGet(() -> PackFile.Header.fresh(sources));
    }

    private static List<String> sourcesOf(List<Contributor> people) {
        return people.stream().map(Contributor::sources).toList();
    }

    /** Only a draft is heard in a borrowed voice; a crate's pack has its own. */
    private Optional<String> borrowedVoice(String language, PackTarget.Snapshot snapshot) {
        return snapshot.path().startsWith("drafts/") ? entries.baseVoice(language) : Optional.empty();
    }

    /** The authors of {@code rows}, without any email address they typed. */
    private List<Contributor> contributorsOf(String language, List<PackRow> rows) {
        Set<UUID> authors =
                entries.authorsOf(rows.stream().map(row -> row.entry().id()).toList());
        return entries.contributors(language).stream()
                .filter(person -> authors.contains(person.user()))
                .map(person -> new Contributor(person.user(), Emails.masked(person.sources()), masked(person.credit())))
                .toList();
    }

    private static Credit masked(Credit credit) {
        return switch (credit) {
            case Credit.Named(String name) -> new Credit.Named(Emails.masked(name));
            case Credit.Alias(String alias) -> new Credit.Alias(Emails.masked(alias));
            case Credit.None none -> none;
        };
    }

    private static List<PackEntry> entriesOf(List<PackRow> rows) {
        return rows.stream().map(PackRow::entry).toList();
    }
}
