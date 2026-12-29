package werger.service;

import java.text.Normalizer;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.Role;
import werger.domain.User;
import werger.ports.Result;

/**
 * Takes a speaker's Sounds and Spelling entries. A change never edits an entry in place: the old one is superseded and
 * the new one waits for review. Callers must already have checked that the user is active.
 */
public class PackEntryService {
    private final PackEntryRepo entries;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public PackEntryService(PackEntryRepo entries, TransactionTemplate transactions, Clock clock) {
        this.entries = entries;
        this.transactions = transactions;
        this.clock = clock;
    }

    public void acceptTerms(User by, String sources, Credit credit) {
        entries.saveTerms(by.id(), sources, credit);
    }

    public Result<EntryError, Language> addLanguage(User by, Language language) {
        return entries.createLanguage(language, by.id()) ? Result.ok(language) : Result.err(new EntryError.Conflict());
    }

    public List<EntryView> list(String language) {
        return entries.list(language);
    }

    /** Stores a new entry; the first entry of a language makes its submitter a speaker of it. */
    public Result<EntryError, PackEntry> save(User by, PackEntry draft) {
        if (!entries.hasTerms(by.id())) {
            return Result.err(new EntryError.TermsMissing());
        }
        PackEntry entry = stamped(draft, by.id());
        return Objects.requireNonNull(transactions.execute(status -> store(entry)));
    }

    /** Supersedes entry {@code id} with {@code draft}. Only its submitter or a maintainer may. */
    public Result<EntryError, PackEntry> replace(User by, UUID id, PackEntry draft) {
        if (!entries.hasTerms(by.id())) {
            return Result.err(new EntryError.TermsMissing());
        }
        return switch (owned(by, id)) {
            case Result.Err<EntryError, EntryView>(EntryError error) -> Result.err(error);
            case Result.Ok<EntryError, EntryView>(EntryView old)
            when !old.entry().language().equals(draft.language()) -> Result.err(new EntryError.NotFound());
            case Result.Ok<EntryError, EntryView>(EntryView old)
            when old.entry().getClass() != draft.getClass() -> Result.err(new EntryError.Conflict());
            case Result.Ok<EntryError, EntryView> _ -> {
                PackEntry entry = stamped(draft, by.id());
                yield Objects.requireNonNull(transactions.execute(status -> swap(status, id, entry)));
            }
        };
    }

    /** Takes entry {@code id} back. Only its submitter or a maintainer may, and never once it has landed. */
    public Result<EntryError, Void> withdraw(User by, UUID id) {
        return switch (owned(by, id)) {
            case Result.Err<EntryError, EntryView>(EntryError error) -> Result.err(error);
            case Result.Ok<EntryError, EntryView> _ ->
                entries.withdraw(id) ? Result.ok(null) : Result.err(new EntryError.Conflict());
        };
    }

    private Result<EntryError, EntryView> owned(User by, UUID id) {
        return entries.find(id)
                .map(view -> mayChange(by, view.entry())
                        ? Result.<EntryError, EntryView>ok(view)
                        : Result.<EntryError, EntryView>err(new EntryError.NotYours()))
                .orElseGet(() -> Result.err(new EntryError.NotFound()));
    }

    private static boolean mayChange(User by, PackEntry entry) {
        return by.role() == Role.MAINTAINER || entry.submitter().equals(by.id());
    }

    private Result<EntryError, PackEntry> store(PackEntry entry) {
        if (!entries.lockLanguage(entry.language())) {
            return Result.err(new EntryError.NotFound());
        }
        boolean first = !entries.hasEntries(entry.language());
        if (!entries.insertIfFree(entry)) {
            return Result.err(new EntryError.Conflict());
        }
        if (first) {
            entries.addSpeaker(entry.language(), entry.submitter());
        }
        return Result.ok(entry);
    }

    /** The old entry goes first, which frees its key and lets only one of two racing changes through. */
    private Result<EntryError, PackEntry> swap(TransactionStatus status, UUID old, PackEntry entry) {
        if (!entries.supersede(old) || !entries.insertIfFree(entry)) {
            status.setRollbackOnly();
            return Result.err(new EntryError.Conflict());
        }
        return Result.ok(entry);
    }

    /**
     * The draft as a new entry of {@code submitter}. Keys, sounds and example words share one Unicode form, so equal
     * letters collide and a spelling's sounds match the sounds they name.
     */
    private PackEntry stamped(PackEntry draft, UUID submitter) {
        return switch (draft) {
            case PackEntry.Sound sound ->
                new PackEntry.Sound(
                        UUID.randomUUID(),
                        sound.language(),
                        submitter,
                        clock.instant(),
                        sound.note(),
                        normalized(sound.symbol()),
                        sound.soundClass(),
                        normalized(sound.exampleWord()));
            case PackEntry.Spelling spelling ->
                new PackEntry.Spelling(
                        UUID.randomUUID(),
                        spelling.language(),
                        submitter,
                        clock.instant(),
                        spelling.note(),
                        normalized(spelling.letters()),
                        normalized(spelling.sounds()),
                        normalized(spelling.exampleWritten()),
                        normalized(spelling.exampleSaid()));
        };
    }

    private static List<String> normalized(List<String> texts) {
        return texts.stream().map(PackEntryService::normalized).toList();
    }

    private static String normalized(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).strip();
    }
}
