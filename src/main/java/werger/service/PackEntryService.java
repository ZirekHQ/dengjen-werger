package werger.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.PessimisticLockingFailureException;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.ListedLanguage;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.User;
import werger.ports.Result;

/**
 * Takes a speaker's Sounds and Spelling entries and their review. A change never edits an entry in place: the old one
 * is superseded and the new one waits for review. A speaker counts only while the account is active; a maintainer's
 * role is taken as given. Callers must already have refused suspended and deleted users.
 */
public class PackEntryService {
    private final PackEntryRepo entries;
    private final AccountGuard accounts;
    private final Clock clock;
    private final Consumer<String> changed;
    private final LandingCheck landing;
    private final HandCheck byHand;

    public PackEntryService(PackEntryRepo entries, AccountGuard accounts, Clock clock) {
        this(entries, accounts, clock, language -> {});
    }

    /**
     * {@code changed} hears the language of each verdict, override, change and withdrawal, after it has committed: any
     * of them can change what the language's pack holds.
     */
    public PackEntryService(PackEntryRepo entries, AccountGuard accounts, Clock clock, Consumer<String> changed) {
        this(entries, accounts, clock, changed, language -> true, _ -> Optional.of(false));
    }

    /**
     * As above; {@code landing} and then {@code byHand} are asked before a withdrawal of an entry that a pull request
     * can have held.
     */
    public PackEntryService(
            PackEntryRepo entries,
            AccountGuard accounts,
            Clock clock,
            Consumer<String> changed,
            LandingCheck landing,
            HandCheck byHand) {
        this.entries = entries;
        this.accounts = accounts;
        this.clock = clock;
        this.changed = changed;
        this.landing = landing;
        this.byHand = byHand;
    }

    public Result<EntryError, Void> acceptTerms(User by, String sources, Credit credit) {
        Optional<String> field = Emails.in(sources)
                ? Optional.of("sources")
                : PackDescription.name(credit).filter(Emails::in).map(_ -> "creditText");
        if (field.isPresent()) {
            return Result.err(new EntryError.EmailAddress(field.get()));
        }
        Result<EntryError, Void> stored = atomically(by.id(), () -> storeTerms(by.id(), sources, credit));
        if (stored instanceof Result.Ok<EntryError, Void>) {
            entries.languagesOf(by.id()).forEach(changed);
        }
        return stored;
    }

    private Result<EntryError, Void> storeTerms(UUID user, String sources, Credit credit) {
        return entries.saveTerms(user, sources, credit) ? Result.ok(null) : Result.err(new EntryError.NotActive());
    }

    private static Optional<EntryError> address(PackEntry entry) {
        return PackInventory.addressField(entry)
                .or(() -> entry.note().filter(Emails::in).map(_ -> "note"))
                .map(EntryError.EmailAddress::new);
    }

    public Optional<Contributor> terms(User of) {
        return entries.terms(of.id());
    }

    public List<ListedLanguage> languages(User viewer) {
        return entries.languages(viewer.id());
    }

    public Result<EntryError, Language> addLanguage(User by, Language language) {
        if (Emails.in(language.name())) {
            return Result.err(new EntryError.EmailAddress("name"));
        }
        return atomically(
                by.id(),
                () -> entries.createLanguage(language, by.id())
                        ? Result.ok(language)
                        : Result.err(new EntryError.Conflict()));
    }

    public List<EntryView> list(String language) {
        return entries.list(language);
    }

    /**
     * Stores a new entry. While a language has no speaker, the submitter of an entry becomes one; after that only its
     * speakers and maintainers add entries.
     */
    public Result<EntryError, PackEntry> save(User by, PackEntry draft) {
        if (!entries.hasTerms(by.id())) {
            return Result.err(new EntryError.TermsMissing());
        }
        PackEntry entry = stamped(draft, by.id());
        // The pack is public, so no field takes an address; publishing checks what it writes again.
        Optional<EntryError> refused = address(entry);
        if (refused.isPresent()) {
            return Result.err(refused.get());
        }
        return atomically(by.id(), () -> store(by, entry));
    }

    /**
     * Supersedes entry {@code id} with {@code draft}. Only its submitter or a maintainer may. A {@code draft} of another
     * language gives {@link EntryError.NotFound}, and one of another kind gives {@link EntryError.Conflict}.
     */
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
                Optional<EntryError> refused = address(entry);
                if (refused.isPresent()) {
                    yield Result.err(refused.get());
                }
                yield announced(entry.language(), atomically(by.id(), () -> swap(id, entry)));
            }
        };
    }

    /**
     * Takes entry {@code id} back. Only its submitter or a maintainer may, and never once it has landed. When the entry
     * stands in for a landed one, that one gets its earlier status back; if another entry holds its key by then, nothing
     * changes and the answer is {@link EntryError.KeyTaken}. An entry that a pull request can have held, and that is
     * neither withdrawn nor recorded as landed, is first checked for a merge; when eDeng cannot be fully checked, the
     * entry is not withdrawn and the answer is {@link EntryError.PackUnchecked}.
     */
    public Result<EntryError, Void> withdraw(User by, UUID id) {
        return switch (owned(by, id)) {
            case Result.Err<EntryError, EntryView>(EntryError error) -> Result.err(error);
            case Result.Ok<EntryError, EntryView>(EntryView old) -> withdrawChecked(by.id(), old);
        };
    }

    private Result<EntryError, Void> withdrawChecked(UUID actor, EntryView old) {
        String language = old.entry().language();
        Optional<EntryError> refusal = needsCheck(old) ? stillHeld(old.entry()) : Optional.empty();
        return refusal.<Result<EntryError, Void>>map(Result::err)
                .orElseGet(() -> announced(
                        language, atomically(actor, () -> takeBack(old.entry().id()))));
    }

    /** Why eDeng's default branch does not let the entry go; empty when it does. */
    private Optional<EntryError> stillHeld(PackEntry entry) {
        Optional<Boolean> held = landing.recordLanded(entry.language()) ? byHand.holds(entry) : Optional.empty();
        return held.map(holds ->
                        holds ? Optional.<EntryError>of(new EntryError.HeldByHand()) : Optional.<EntryError>empty())
                .orElseGet(() -> Optional.of(new EntryError.PackUnchecked()));
    }

    /**
     * True when a pull request can have held the entry, and it is neither withdrawn nor recorded as landed. No pull
     * request has held an entry that waits or is rejected in its first round. A landed entry that eDeng has dropped is
     * not checked, so it is refused until a publishing run settles its language.
     */
    private boolean needsCheck(EntryView view) {
        return view.status() != PackEntryStatus.SUPERSEDED
                && entries.reviewState(view.entry().id())
                        .filter(state -> !state.landed())
                        .filter(state -> PackRows.everConfirmed(view.status(), state.round()))
                        .isPresent();
    }

    /** The oldest entry waiting for {@code reviewer}; empty also when they do not speak the language. */
    public Optional<EntryView> nextForReview(User reviewer, String language) {
        return entries.isSpeaker(language, reviewer.id())
                ? entries.oldestPendingFor(language, reviewer.id())
                : Optional.empty();
    }

    /**
     * Records a second speaker's verdict and answers the status it leaves. The maintainer who confirmed a marked entry
     * alone gets {@link EntryError.Conflict}. Rejecting a change of a landed entry gives the old one its earlier status
     * back; if another entry holds its key by then, nothing changes and the answer is {@link EntryError.KeyTaken}.
     */
    public Result<EntryError, PackEntryStatus> review(
            User reviewer, UUID id, ReviewVerdict verdict, Optional<String> comment) {
        if (comment.filter(Emails::in).isPresent()) {
            return Result.err(new EntryError.EmailAddress("comment"));
        }
        Optional<PackEntry> entry = entries.find(id).map(EntryView::entry);
        Optional<ReviewState> read = entries.reviewState(id);
        if (entry.isEmpty() || read.isEmpty()) {
            return Result.err(new EntryError.NotFound());
        }
        if (entries.authorsOf(List.of(id)).contains(reviewer.id())) {
            return Result.err(new EntryError.OwnEntry());
        }
        if (!entries.isSpeaker(entry.get().language(), reviewer.id())) {
            return Result.err(new EntryError.NotASpeaker());
        }
        return announced(
                entry.get().language(), decide(id, read.get(), new Judgement(reviewer.id(), verdict, comment)));
    }

    private <T> Result<EntryError, T> announced(String language, Result<EntryError, T> result) {
        if (result instanceof Result.Ok<EntryError, T>) {
            changed.accept(language);
        }
        return result;
    }

    /**
     * Lets a maintainer confirm a waiting entry without a second speaker, which marks it. An entry already in the pack
     * becomes {@code LANDED}, any other {@code ONE_SPEAKER}. While the latest verdict on the entry is a rejection, the
     * answer is {@link EntryError.RejectedBySpeaker}.
     */
    public Result<EntryError, PackEntryStatus> override(User maintainer, UUID id) {
        if (maintainer.role() != Role.MAINTAINER) {
            return Result.err(new EntryError.NotMaintainer());
        }
        Optional<String> language = entries.find(id).map(view -> view.entry().language());
        Optional<ReviewState> read = entries.reviewState(id);
        if (language.isEmpty() || read.isEmpty()) {
            return Result.err(new EntryError.NotFound());
        }
        return announced(
                language.get(), atomically(maintainer.id(), () -> confirmAlone(id, read.get(), maintainer.id())));
    }

    // A rejection that commits after this check also changes the status or the round, so move() refuses.
    private Result<EntryError, PackEntryStatus> confirmAlone(UUID id, ReviewState from, UUID maintainer) {
        if (entries.lastVerdictRejects(id)) {
            return Result.err(new EntryError.RejectedBySpeaker());
        }
        PackEntryStatus confirmed = from.landed() ? PackEntryStatus.LANDED : PackEntryStatus.ONE_SPEAKER;
        ReviewState to = new ReviewState(confirmed, Optional.of(maintainer), from.round(), from.landed());
        return from.status() == PackEntryStatus.PENDING_REVIEW && entries.move(id, from, to)
                ? Result.ok(to.status())
                : Result.err(new EntryError.Conflict());
    }

    private record Judgement(UUID reviewer, ReviewVerdict verdict, Optional<String> comment) {}

    private Result<EntryError, PackEntryStatus> decide(UUID id, ReviewState from, Judgement judgement) {
        // Read once, checked here: move() refuses if the entry was marked or reopened since the read.
        return after(from, judgement.verdict())
                .filter(to -> !from.overriddenBy().equals(Optional.of(judgement.reviewer())))
                .map(to -> atomically(judgement.reviewer(), () -> settle(id, from, to, judgement)))
                .orElseGet(() -> Result.err(new EntryError.Conflict()));
    }

    /** Where a verdict takes an entry; empty when the entry takes no verdict. */
    private static Optional<ReviewState> after(ReviewState from, ReviewVerdict verdict) {
        boolean approved = verdict == ReviewVerdict.APPROVED;
        PackEntryStatus confirmed = from.landed() ? PackEntryStatus.LANDED : PackEntryStatus.APPROVED;
        return switch (from.status()) {
            case PENDING_REVIEW -> Optional.of(from.decided(approved ? confirmed : PackEntryStatus.REJECTED));
            case ONE_SPEAKER -> Optional.of(approved ? from.decided(PackEntryStatus.APPROVED) : from.reopened());
            case LANDED ->
                Optional.of(approved ? from.decided(PackEntryStatus.LANDED) : from.reopened())
                        .filter(to -> from.oneSpeaker());
            case APPROVED, REJECTED, SUPERSEDED -> Optional.empty();
        };
    }

    // The review goes first: its trigger locks the entry, so a second verdict waits and then finds the round taken.
    private Result<EntryError, PackEntryStatus> settle(UUID id, ReviewState from, ReviewState to, Judgement judgement) {
        boolean recorded =
                entries.addReview(id, from.round(), judgement.reviewer(), judgement.verdict(), judgement.comment());
        if (!recorded || !entries.move(id, from, to)) {
            return Result.err(new EntryError.Conflict());
        }
        return to.status() == PackEntryStatus.REJECTED ? restored(id, to.status()) : Result.ok(to.status());
    }

    // The holder is looked up first, because a failed restore aborts the transaction.
    private <T> Result<EntryError, T> restored(UUID id, T answer) {
        Optional<UUID> holder = entries.holderOfLandedKey(id);
        if (holder.isPresent()) {
            return Result.err(new EntryError.KeyTaken(holder.get()));
        }
        return entries.restoreLanded(id) ? Result.ok(answer) : Result.err(new EntryError.Conflict());
    }

    /** Runs {@code work} as a save of {@code actor}, which an error or a lost lock rolls back. */
    private <T> Result<EntryError, T> atomically(UUID actor, Supplier<Result<EntryError, T>> work) {
        try {
            return accounts.save(actor, new EntryError.AccountDeleted(), work);
        } catch (PessimisticLockingFailureException _) {
            return Result.err(new EntryError.Conflict());
        }
    }

    private Result<EntryError, Void> takeBack(UUID id) {
        return entries.withdraw(id) ? restored(id, null) : Result.err(new EntryError.Conflict());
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

    private Result<EntryError, PackEntry> store(User by, PackEntry entry) {
        return asContributor(by, entry.language(), first -> insert(entry, first));
    }

    private Result<EntryError, PackEntry> insert(PackEntry entry, boolean first) {
        if (!entries.insertIfFree(entry)) {
            return Result.err(new EntryError.Conflict());
        }
        if (first) {
            entries.addSpeaker(entry.language(), entry.submitter());
        }
        return Result.ok(entry);
    }

    /**
     * Runs {@code work} for someone who may add to the language, holding its row. {@code work} hears whether the language
     * has no speaker yet.
     */
    private <T> Result<EntryError, T> asContributor(
            User by, String language, Function<Boolean, Result<EntryError, T>> work) {
        if (!entries.lockLanguage(language)) {
            return Result.err(new EntryError.NotFound());
        }
        boolean first = !entries.hasSpeaker(language);
        if (!first && !mayAdd(by, language)) {
            return Result.err(new EntryError.NotASpeaker());
        }
        return work.apply(first);
    }

    private boolean mayAdd(User by, String language) {
        return by.role() == Role.MAINTAINER || entries.isSpeaker(language, by.id());
    }

    /**
     * Stores the voice the language is heard in. Whoever may add an entry may choose it, and choosing makes nobody a
     * speaker. A change of the stored voice is announced, because an open pull request names it.
     */
    public Result<EntryError, Void> chooseBaseVoice(User by, String language, String key) {
        if (!entries.hasTerms(by.id())) {
            return Result.err(new EntryError.TermsMissing());
        }
        Result<EntryError, Boolean> stored =
                atomically(by.id(), () -> asContributor(by, language, _ -> storeBaseVoice(language, key)));
        return switch (stored) {
            case Result.Err<EntryError, Boolean>(EntryError error) -> Result.err(error);
            case Result.Ok<EntryError, Boolean>(Boolean differs) ->
                Boolean.TRUE.equals(differs) ? announced(language, Result.ok(null)) : Result.ok(null);
        };
    }

    /** True when {@code key} differs from the voice stored before. */
    private Result<EntryError, Boolean> storeBaseVoice(String language, String key) {
        boolean differs = !entries.baseVoice(language).equals(Optional.of(key));
        entries.setBaseVoice(language, key);
        return Result.ok(differs);
    }

    /** The old entry goes first, which frees its key and lets only one of two racing changes through. */
    private Result<EntryError, PackEntry> swap(UUID old, PackEntry entry) {
        Optional<UUID> landed = entries.landedBehind(old);
        if (!entries.supersede(old) || !entries.insertIfFree(entry)) {
            return Result.err(new EntryError.Conflict());
        }
        entries.recordReplacement(entry.id(), old);
        landed.ifPresent(id -> entries.standFor(entry.id(), id));
        return Result.ok(entry);
    }

    /**
     * The draft as a new entry of {@code submitter}. Every text but the note takes its {@link PackEntry#storedForm},
     * so equal letters collide and a spelling's sounds match the sounds they name.
     */
    private PackEntry stamped(PackEntry draft, UUID submitter) {
        return stamped(draft, submitter, clock.instant());
    }

    /** The draft as saving it would store its texts. */
    public static PackEntry asStored(PackEntry draft) {
        return stamped(draft, draft.submitter(), draft.submittedAt());
    }

    private static PackEntry stamped(PackEntry draft, UUID submitter, Instant at) {
        return switch (draft) {
            case PackEntry.Sound sound ->
                new PackEntry.Sound(
                        UUID.randomUUID(),
                        sound.language(),
                        submitter,
                        at,
                        sound.note(),
                        PackEntry.storedForm(sound.symbol()),
                        sound.soundClass(),
                        PackEntry.storedForm(sound.exampleWord()));
            case PackEntry.Spelling spelling ->
                new PackEntry.Spelling(
                        UUID.randomUUID(),
                        spelling.language(),
                        submitter,
                        at,
                        spelling.note(),
                        PackEntry.storedForm(spelling.letters()),
                        normalized(spelling.sounds()),
                        PackEntry.storedForm(spelling.exampleWritten()),
                        normalized(spelling.exampleSaid()));
        };
    }

    private static List<String> normalized(List<String> texts) {
        return texts.stream().map(PackEntry::storedForm).toList();
    }
}
