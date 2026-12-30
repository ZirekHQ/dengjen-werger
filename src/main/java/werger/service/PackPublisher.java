package werger.service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.transaction.support.TransactionTemplate;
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
 * anything Werger did not write is not changed, and Werger closes its open pull request for it.
 */
public class PackPublisher {
    // The code becomes part of a path and of a branch name.
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{3}");

    private final PackEntryRepo entries;
    private final PackTarget target;
    private final TransactionTemplate transactions;
    private final PackLock lock;

    public PackPublisher(PackEntryRepo entries, PackTarget target, TransactionTemplate transactions, PackLock lock) {
        this.entries = entries;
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
            return nothingToPropose(language, new PackPublication.Foreign(snapshot.path()), held);
        }
        settle(language, rows, entry -> existing.map(pack -> pack.holds(entry)).orElse(false));
        return proposeChanges(language, snapshot, existing, held);
    }

    private void settle(String language, List<PackRow> read, Predicate<PackEntry> holds) {
        transactions.executeWithoutResult(status ->
                PackSettlement.changes(read, entries.lockRows(language), holds).forEach(entries::store));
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
        return target.propose(language, snapshot, content, description, held)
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
