package werger.service;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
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

    private Result<SourceError, PackPublication> publishLocked(String language, BooleanSupplier held) {
        return target.current(language)
                .<Result<SourceError, PackPublication>>fold(
                        Result::err, current -> publishOnto(language, current, held));
    }

    private Result<SourceError, PackPublication> publishOnto(
            String language, PackTarget.Snapshot snapshot, BooleanSupplier held) {
        List<PackRow> rows = entries.packRows(language);
        Optional<ExistingPack> existing =
                snapshot.content().flatMap(text -> ExistingPack.read(text, language, entriesOf(rows)));
        if (snapshot.content().isPresent() && existing.isEmpty()) {
            return publishBeside(language, rows, snapshot, held);
        }
        Predicate<PackEntry> holds =
                entry -> existing.map(pack -> pack.holds(entry)).orElse(false);
        settle(language, () -> PackSettlement.changes(rows, entries.lockRows(language), holds));
        handRules.clear(language);
        return proposeChanges(language, snapshot, existing, held);
    }

    private void settle(String language, Supplier<List<PackRow>> changes) {
        transactions.executeWithoutResult(status -> changes.get().forEach(entries::store));
    }

    /** The manifest holds hand-written parts, so only the word file beside it may change. */
    private Result<SourceError, PackPublication> publishBeside(
            String language, List<PackRow> rows, PackTarget.Snapshot manifest, BooleanSupplier held) {
        return target.beside(manifest, WordFile.NAME)
                .<Result<SourceError, PackPublication>>fold(
                        Result::err, words -> publishWords(language, rows, manifest, words, held));
    }

    private Result<SourceError, PackPublication> publishWords(
            String language,
            List<PackRow> rows,
            PackTarget.Snapshot manifest,
            PackTarget.Snapshot words,
            BooleanSupplier held) {
        Optional<String> file = words.content();
        Optional<WordRules> rules = file.flatMap(_ -> manifest.content()).flatMap(WordRules::of);
        if (rules.isEmpty()) {
            return nothingToPropose(language, new PackPublication.Foreign(manifest.path()), held);
        }
        if (!WordFile.wrote(file.orElseThrow(), entriesOf(rows))) {
            return nothingToPropose(language, new PackPublication.Foreign(words.path()), held);
        }
        PackSettlement.Holding holding = WordFile.holding(file.orElseThrow(), rules.orElseThrow());
        settle(language, () -> PackSettlement.changes(rows, entries.lockRows(language), holding));
        return proposeWords(language, words, rules.orElseThrow(), held);
    }

    private Result<SourceError, PackPublication> proposeWords(
            String language, PackTarget.Snapshot words, WordRules rules, BooleanSupplier held) {
        WordList list = listHandRules(language, rules);
        if (words.content().equals(Optional.of(list.content()))) {
            return nothingToPropose(language, new PackPublication.UpToDate(), held);
        }
        String description = PackDescription.ofWords(
                list.rows(), list.leftOut(), contributorsOf(language, list.rows()), borrowedVoice(language, words));
        return send(language, words, list.content(), description, list.waiting(), held);
    }

    /** The word list of the stored entries, with the rules it cannot hold brought up to date from the same read. */
    private WordList listHandRules(String language, WordRules rules) {
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PackRow> stored = entries.packRows(language);
            WordList list = WordList.of(stored, rules);
            HandRules.of(stored, list.ruled(), rules.inventory()).update(language, handRules);
            return list;
        }));
    }

    private Result<SourceError, PackPublication> proposeChanges(
            String language, PackTarget.Snapshot snapshot, Optional<ExistingPack> existing, BooleanSupplier held) {
        List<PackRow> inPack = PackRows.inPack(entries.packRows(language));
        List<PackEntry> kept = PackFile.kept(entriesOf(inPack));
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
        String content = PackFile.render(language, entriesOf(rows), header(existing, people));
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

    /** The submitters of {@code rows}, without any email address they typed. */
    private List<Contributor> contributorsOf(String language, List<PackRow> rows) {
        Set<UUID> submitters = rows.stream().map(row -> row.entry().submitter()).collect(Collectors.toSet());
        return entries.contributors(language).stream()
                .filter(person -> submitters.contains(person.user()))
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
