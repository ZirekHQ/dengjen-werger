package werger.service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
 * Brings confirmed pack entries into eDeng through one pull request per language. Each run starts from the file on the
 * default branch, so a merged pull request settles its entries and the next run proposes only what has changed. A file
 * that holds anything Werger did not write is left alone.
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
        return lock.holding(language, () -> publishLocked(language))
                .orElseGet(() -> Result.ok(new PackPublication.Busy()));
    }

    private Result<SourceError, PackPublication> publishLocked(String language) {
        return target.current(language)
                .<Result<SourceError, PackPublication>>fold(Result::err, current -> publishOnto(language, current));
    }

    private Result<SourceError, PackPublication> publishOnto(String language, PackTarget.Snapshot snapshot) {
        List<PackRow> rows = entries.packRows(language);
        Optional<ExistingPack> existing =
                snapshot.content().flatMap(text -> ExistingPack.read(text, language, entriesOf(rows)));
        if (snapshot.content().isPresent() && existing.isEmpty()) {
            return nothingToPropose(language, new PackPublication.Foreign(snapshot.path()));
        }
        existing.ifPresent(pack -> settle(rows, pack));
        return proposeChanges(language, snapshot, existing);
    }

    private void settle(List<PackRow> rows, ExistingPack pack) {
        // Newest first: an entry has not landed when the change that replaced it has.
        transactions.executeWithoutResult(status -> rows.reversed().stream()
                .filter(row -> PackRows.mayHaveLanded(row) && pack.holds(row.entry()))
                .forEach(entries::settle));
    }

    private Result<SourceError, PackPublication> proposeChanges(
            String language, PackTarget.Snapshot snapshot, Optional<ExistingPack> existing) {
        List<PackRow> inPack = PackRows.inPack(entries.packRows(language));
        List<PackEntry> kept = PackFile.kept(entriesOf(inPack));
        if (!PackFile.hasRule(kept)) {
            return nothingToPropose(language, new PackPublication.NoSpelling());
        }
        boolean unchanged = existing.map(
                        pack -> PackFile.render(language, kept, pack.header()).equals(pack.text()))
                .orElse(false);
        if (unchanged) {
            return nothingToPropose(language, new PackPublication.UpToDate());
        }
        Set<PackEntry> held = Set.copyOf(kept);
        List<PackRow> rows =
                inPack.stream().filter(row -> held.contains(row.entry())).toList();
        return propose(language, snapshot, existing, rows);
    }

    /** Closes an open pull request: its content is out of date, or would overwrite what Werger did not write. */
    private Result<SourceError, PackPublication> nothingToPropose(String language, PackPublication outcome) {
        return target.withdraw(language)
                .<Result<SourceError, PackPublication>>fold(Result::err, _ -> Result.ok(outcome));
    }

    private Result<SourceError, PackPublication> propose(
            String language, PackTarget.Snapshot snapshot, Optional<ExistingPack> existing, List<PackRow> rows) {
        List<Contributor> people = contributorsOf(language, rows);
        String content = PackFile.render(language, entriesOf(rows), header(existing, people));
        String description = PackDescription.of(rows, people, borrowedVoice(language, snapshot));
        List<UUID> waiting = rows.stream()
                .filter(row -> !row.state().landed())
                .map(row -> row.entry().id())
                .toList();
        return target.propose(language, snapshot, content, description)
                .<Result<SourceError, PackPublication>>fold(
                        Result::err, pullRequest -> Result.ok(new PackPublication.Proposed(pullRequest, waiting)));
    }

    /** An existing pack keeps its versions; only its source follows the people in it. */
    private static PackFile.Header header(Optional<ExistingPack> existing, List<Contributor> people) {
        List<String> sources = people.stream().map(Contributor::sources).toList();
        return existing.map(pack -> pack.header().withSource(sources)).orElseGet(() -> PackFile.Header.fresh(sources));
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
                .map(person -> new Contributor(person.user(), Emails.mask(person.sources()), masked(person.credit())))
                .toList();
    }

    private static Credit masked(Credit credit) {
        return switch (credit) {
            case Credit.Named(String name) -> new Credit.Named(Emails.mask(name));
            case Credit.Alias(String alias) -> new Credit.Alias(Emails.mask(alias));
            case Credit.None none -> none;
        };
    }

    private static List<PackEntry> entriesOf(List<PackRow> rows) {
        return rows.stream().map(PackRow::entry).toList();
    }
}
