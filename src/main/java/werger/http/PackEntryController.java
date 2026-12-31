package werger.http;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.HandRule;
import werger.domain.Language;
import werger.domain.ListedLanguage;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewVerdict;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.http.PronunciationFixController.Problem;
import werger.ports.Result;
import werger.service.DirectionMarks;
import werger.service.EntryError;
import werger.service.HandRuleService;
import werger.service.PackEntryService;

/** The volunteer site's calls: the terms, new languages, and the Sounds and Spelling of a language. */
@RestController
public class PackEntryController {
    static final String INVALID_ENTRY_DETAIL = "fill in every field of a sound or a spelling, within its length limit";

    private static final String SOUND = "sound";
    private static final String SPELLING = "spelling";

    private final PackEntryService service;
    private final PackEntryRepo entries;
    private final HandRuleService handRules;

    /**
     * An entry as the volunteer typed it. {@code kind} is {@code sound} or {@code spelling}; only the fields of that
     * kind are read.
     */
    public record EntryForm(
            String kind,
            String symbol,
            SoundClass soundClass,
            String exampleWord,
            String letters,
            List<String> sounds,
            String exampleWritten,
            List<String> exampleSaid,
            String note) {
        /** The first field that enters the pack and holds a direction mark. */
        Optional<String> markedField() {
            return packFields()
                    .filter(field -> DirectionMarks.in(field.text()))
                    .map(Field::name)
                    .findFirst();
        }

        private Stream<Field> packFields() {
            return switch (Objects.requireNonNullElse(kind, "")) {
                case SOUND -> Stream.of(Field.of("symbol", symbol), Field.of("exampleWord", exampleWord));
                case SPELLING ->
                    Stream.of(
                            Field.of("letters", letters),
                            Field.of("sounds", sounds),
                            Field.of("exampleWritten", exampleWritten),
                            Field.of("exampleSaid", exampleSaid));
                default -> Stream.empty();
            };
        }

        Optional<PackEntry> draft(String language) {
            if (note != null && !(TypedText.storable(note) && TypedText.fits(note, TypedText.MAX_LONG_TEXT))) {
                return Optional.empty();
            }
            return switch (Objects.requireNonNullElse(kind, "")) {
                case SOUND -> sound(language);
                case SPELLING -> spelling(language);
                default -> Optional.empty();
            };
        }

        private Optional<PackEntry> sound(String language) {
            if (soundClass == null
                    || !TypedText.key(symbol)
                    || !TypedText.entryText(exampleWord, TypedText.MAX_EXAMPLE)) {
                return Optional.empty();
            }
            return Optional.of(new PackEntry.Sound(
                    UUID.randomUUID(),
                    language,
                    UUID.randomUUID(),
                    Instant.EPOCH,
                    typedNote(),
                    symbol,
                    soundClass,
                    exampleWord.strip()));
        }

        private Optional<PackEntry> spelling(String language) {
            if (!TypedText.key(letters)
                    || !TypedText.entryText(exampleWritten, TypedText.MAX_EXAMPLE)
                    || !TypedText.keys(sounds)
                    || !TypedText.examples(exampleSaid)) {
                return Optional.empty();
            }
            return Optional.of(new PackEntry.Spelling(
                    UUID.randomUUID(),
                    language,
                    UUID.randomUUID(),
                    Instant.EPOCH,
                    typedNote(),
                    letters,
                    sounds,
                    exampleWritten.strip(),
                    exampleSaid));
        }

        private Optional<String> typedNote() {
            return Optional.ofNullable(note)
                    .filter(text -> !TypedText.blank(text))
                    .map(String::strip);
        }
    }

    private record Field(String name, String text) {
        static Field of(String name, String text) {
            return new Field(name, Objects.requireNonNullElse(text, ""));
        }

        static Field of(String name, List<String> texts) {
            return new Field(name, String.join("", Objects.requireNonNullElse(texts, List.<String>of())));
        }
    }

    /** A refusal that one field of the typed form caused. */
    public record FieldProblem(String error, String detail, String field) {}

    /**
     * An entry as the page shows it, without its submitter. The fields of the other kind are null. {@code oneSpeaker}
     * says that a maintainer alone confirmed it, and {@code mine} that the caller submitted it.
     */
    public record EntryResponse(
            UUID id,
            String kind,
            String status,
            boolean oneSpeaker,
            String note,
            String symbol,
            SoundClass soundClass,
            String exampleWord,
            String letters,
            List<String> sounds,
            String exampleWritten,
            List<String> exampleSaid,
            boolean waitingForMaintainer,
            boolean mine,
            EntryView.Holder leftOutFor) {
        /** {@code waiting} holds the rules of the entry's language that no maintainer has confirmed. */
        static EntryResponse of(EntryView view, Set<HandRule> waiting, User viewer) {
            PackEntry entry = view.entry();
            boolean mine = entry.submitter().equals(viewer.id());
            String state = view.status().name().toLowerCase(Locale.ROOT);
            String note = entry.note().orElse(null);
            boolean waits = waiting.contains(HandRule.of(entry));
            return switch (entry) {
                case PackEntry.Sound s ->
                    new EntryResponse(
                            s.id(),
                            SOUND,
                            state,
                            view.oneSpeaker(),
                            note,
                            s.symbol(),
                            s.soundClass(),
                            s.exampleWord(),
                            null,
                            null,
                            null,
                            null,
                            waits,
                            mine,
                            null);
                case PackEntry.Spelling s ->
                    new EntryResponse(
                            s.id(),
                            SPELLING,
                            state,
                            view.oneSpeaker(),
                            note,
                            null,
                            null,
                            null,
                            s.letters(),
                            s.sounds(),
                            s.exampleWritten(),
                            s.exampleSaid(),
                            waits,
                            mine,
                            view.holder().orElse(null));
            };
        }
    }

    /** A reviewer's decision. A blank {@code comment} counts as none. */
    public record EntryVerdict(ReviewVerdict verdict, String comment) {
        boolean usable() {
            return verdict != null
                    && (comment == null
                            || TypedText.storable(comment) && TypedText.fits(comment, TypedText.MAX_LONG_TEXT));
        }

        Optional<String> typedComment() {
            return Optional.ofNullable(comment)
                    .filter(text -> !TypedText.blank(text))
                    .map(String::strip);
        }
    }

    /** A language to add. */
    public record NewLanguage(String code, String name) {}

    /** The acceptance of the CC0-1.0 terms. {@code credit} is {@code named}, {@code alias} or {@code none}. */
    public record Terms(String sources, String credit, String creditText) {
        Optional<Credit> parsedCredit() {
            boolean typed = TypedText.filled(creditText, TypedText.MAX_NAME);
            return switch (Objects.requireNonNullElse(credit, "")) {
                case "named" -> typed ? Optional.of(new Credit.Named(creditText.strip())) : Optional.empty();
                case "alias" -> typed ? Optional.of(new Credit.Alias(creditText.strip())) : Optional.empty();
                case "none" -> Optional.of(new Credit.None());
                default -> Optional.empty();
            };
        }

        /** The stored terms in the words {@link #parsedCredit} reads. */
        static Terms of(Contributor stored) {
            String sources = stored.sources();
            return switch (stored.credit()) {
                case Credit.Named(String name) -> new Terms(sources, "named", name);
                case Credit.Alias(String alias) -> new Terms(sources, "alias", alias);
                case Credit.None _ -> new Terms(sources, "none", null);
            };
        }
    }

    /**
     * Serves entries through {@code service}, reading single entries from {@code entries}.
     *
     * @param service changing the pack
     * @param entries the entry repository
     * @param handRules the rules that wait for a maintainer
     */
    public PackEntryController(PackEntryService service, PackEntryRepo entries, HandRuleService handRules) {
        this.service = service;
        this.entries = entries;
        this.handRules = handRules;
    }

    /**
     * Records that the volunteer accepts the terms, where their knowledge comes from and how to name them.
     *
     * @param user the signed-in volunteer
     * @param terms their choices
     * @return 204, 403 if the account is no longer active, or 422 if sources or credit are unusable
     */
    @PutMapping("/volunteer/terms")
    public ResponseEntity<Object> accept(User user, @RequestBody Terms terms) {
        Optional<Credit> credit = terms.parsedCredit();
        if (credit.isEmpty() || !TypedText.filled(terms.sources(), TypedText.MAX_LONG_TEXT)) {
            return unprocessable("invalid-terms", "name your sources and choose named, alias or none");
        }
        return service.acceptTerms(user, terms.sources().strip(), credit.get())
                .fold(
                        PackEntryController::refused,
                        done -> ResponseEntity.noContent().build());
    }

    /**
     * The terms the volunteer accepted.
     *
     * @param user the signed-in volunteer
     * @return 200 with their choices, or 204 when they have not accepted the terms
     */
    @GetMapping("/volunteer/terms")
    public ResponseEntity<Terms> terms(User user) {
        return service.terms(user)
                .map(stored -> ResponseEntity.ok(Terms.of(stored)))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * Every language, by name and then code.
     *
     * @param user the signed-in volunteer
     * @return each language, with whether they speak it
     */
    @GetMapping("/languages")
    public List<ListedLanguage> languages(User user) {
        return service.languages(user);
    }

    /**
     * Adds a language.
     *
     * @param user the signed-in volunteer
     * @param language its code and name
     * @return 201, 409 if the code is taken, or 422
     */
    @PostMapping("/languages")
    public ResponseEntity<Object> addLanguage(User user, @RequestBody NewLanguage language) {
        String code = Objects.requireNonNullElse(language.code(), "");
        String name = Objects.requireNonNullElse(language.name(), "").strip();
        if (!code.matches("[a-z]{3}") || !TypedText.filled(name, TypedText.MAX_NAME)) {
            return unprocessable("invalid-language", "a language needs a code of three lowercase letters and a name");
        }
        return service.addLanguage(user, new Language(code, name))
                .fold(
                        error -> switch (error) {
                            case EntryError.Conflict _ ->
                                problem(HttpStatus.CONFLICT, "language-exists", "this code is already in use");
                            default -> refused(error);
                        },
                        added -> ResponseEntity.status(HttpStatus.CREATED).body(added));
    }

    /**
     * The entries of a language.
     *
     * @param user the signed-in volunteer
     * @param code the language
     * @return each entry with its status
     */
    @GetMapping("/languages/{code}/entries")
    public List<EntryResponse> list(User user, @PathVariable String code) {
        Set<HandRule> waiting = handRules.waitingFor(code);
        return service.list(code).stream()
                .map(view -> EntryResponse.of(view, waiting, user))
                .toList();
    }

    /**
     * Stores a new entry for review.
     *
     * @param user the signed-in volunteer
     * @param code the language
     * @param form what they typed
     * @return 201, 403, 404, 409 or 422
     */
    @PostMapping("/languages/{code}/entries")
    public ResponseEntity<Object> save(User user, @PathVariable String code, @RequestBody EntryForm form) {
        return form.markedField()
                .map(PackEntryController::directionMark)
                .orElseGet(() -> form.draft(code)
                        .map(draft -> created(user, service.save(user, draft)))
                        .orElseGet(PackEntryController::invalidEntry));
    }

    /**
     * Changes an entry, which sends it back to review.
     *
     * @param user the signed-in volunteer
     * @param code the language
     * @param id the entry to change
     * @param form what they typed
     * @return 201 with the new entry, or 403, 404, 409 or 422
     */
    @PutMapping("/languages/{code}/entries/{id}")
    public ResponseEntity<Object> replace(
            User user, @PathVariable String code, @PathVariable UUID id, @RequestBody EntryForm form) {
        return form.markedField()
                .map(PackEntryController::directionMark)
                .orElseGet(() -> form.draft(code)
                        .map(draft -> created(user, service.replace(user, id, draft)))
                        .orElseGet(PackEntryController::invalidEntry));
    }

    /**
     * Withdraws an entry.
     *
     * @param user the signed-in volunteer
     * @param code the language
     * @param id the entry
     * @return 204, or 403, 404, 409, or 503 when eDeng cannot be fully checked
     */
    @DeleteMapping("/languages/{code}/entries/{id}")
    public ResponseEntity<Object> withdraw(User user, @PathVariable String code, @PathVariable UUID id) {
        return inLanguage(code, id, () -> service.withdraw(user, id));
    }

    /**
     * The oldest entry waiting for this speaker's review.
     *
     * @param user the signed-in reviewer
     * @param code the language
     * @return 200 with the entry, or 204 when nothing is waiting for them
     */
    @GetMapping("/languages/{code}/entries/next")
    public ResponseEntity<EntryResponse> next(User user, @PathVariable String code) {
        return service.nextForReview(user, code)
                .map(view -> ResponseEntity.ok(EntryResponse.of(view, handRules.waitingFor(code), user)))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    /**
     * Records a second speaker's verdict on an entry.
     *
     * @param user the signed-in reviewer
     * @param code the language
     * @param id the entry
     * @param form the verdict and an optional comment
     * @return 204, or 403, 404, 409 or 422
     */
    @PostMapping("/languages/{code}/entries/{id}/review")
    public ResponseEntity<Object> review(
            User user, @PathVariable String code, @PathVariable UUID id, @RequestBody EntryVerdict form) {
        if (!form.usable()) {
            return unprocessable("invalid-review", "say APPROVED or REJECTED, with a comment within its length limit");
        }
        return inLanguage(code, id, () -> service.review(user, id, form.verdict(), form.typedComment()));
    }

    /**
     * Lets a maintainer confirm a waiting entry without a second speaker.
     *
     * @param user the signed-in maintainer
     * @param code the language
     * @param id the entry
     * @return 204, or 403, 404 or 409
     */
    @PostMapping("/languages/{code}/entries/{id}/override")
    public ResponseEntity<Object> override(User user, @PathVariable String code, @PathVariable UUID id) {
        return inLanguage(code, id, () -> service.override(user, id));
    }

    /** Runs {@code call} only for an entry of the language in the path, and answers 204 when it succeeds. */
    private <T> ResponseEntity<Object> inLanguage(String code, UUID id, Supplier<Result<EntryError, T>> call) {
        boolean here = entries.find(id)
                .map(EntryView::entry)
                .filter(entry -> entry.language().equals(code))
                .isPresent();
        if (!here) {
            return refused(new EntryError.NotFound());
        }
        return call.get()
                .fold(
                        PackEntryController::refused,
                        done -> ResponseEntity.noContent().build());
    }

    private ResponseEntity<Object> created(User by, Result<EntryError, PackEntry> result) {
        return result.fold(
                PackEntryController::refused,
                entry -> ResponseEntity.status(HttpStatus.CREATED)
                        .body(EntryResponse.of(
                                new EntryView(entry, PackEntryStatus.PENDING_REVIEW),
                                handRules.waitingFor(entry.language()),
                                by)));
    }

    static ResponseEntity<Object> refused(EntryError error) {
        return switch (error) {
            case EntryError.Conflict _ ->
                problem(
                        HttpStatus.CONFLICT,
                        "conflict",
                        "another entry holds this, or the entry has landed, changed or been reviewed");
            case EntryError.EmailAddress(String field) ->
                fieldProblem("email-address", field + " must not hold an email address", field);
            case EntryError.KeyTaken(UUID holder) ->
                problem(
                        HttpStatus.CONFLICT,
                        "key-taken",
                        "entry " + holder + " holds the key of the landed entry this one changes");
            case EntryError.RejectedBySpeaker _ ->
                problem(
                        HttpStatus.CONFLICT,
                        "rejected-by-speaker",
                        "a speaker rejected this entry; a maintainer can save a corrected one");
            case EntryError.OwnEntry _ -> problem(HttpStatus.FORBIDDEN, "own-entry", "nobody reviews their own entry");
            case EntryError.NotMaintainer _ ->
                problem(HttpStatus.FORBIDDEN, "not-a-maintainer", "only a maintainer may do this");
            case EntryError.NotFound _ -> problem(HttpStatus.NOT_FOUND, "not-found", "no such language or entry");
            case EntryError.PackUnchecked _ ->
                problem(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "pack-unchecked",
                        "eDeng could not be fully checked for a merge, so the entry was not withdrawn; try again");
            case EntryError.HeldByHand _ ->
                problem(
                        HttpStatus.CONFLICT,
                        "held-by-hand",
                        "a maintainer edited a file of eDeng that still holds this entry, so it was not withdrawn");
            case EntryError.NotYours _ ->
                problem(HttpStatus.FORBIDDEN, "not-yours", "only the submitter or a maintainer may do this");
            case EntryError.NotASpeaker _ ->
                problem(HttpStatus.FORBIDDEN, "not-a-speaker", "only a speaker of this language may do this");
            case EntryError.NotActive _ -> problem(HttpStatus.FORBIDDEN, "not-active", "account is no longer active");
            case EntryError.AccountDeleted _ -> throw SignedInUser.accountDeleted();
            case EntryError.TermsMissing _ ->
                problem(HttpStatus.FORBIDDEN, "terms-missing", "accept the volunteer terms first");
        };
    }

    static ResponseEntity<Object> invalidEntry() {
        return unprocessable("invalid-entry", INVALID_ENTRY_DETAIL);
    }

    private static ResponseEntity<Object> directionMark(String field) {
        String detail = "the " + label(field) + " must not hold an invisible character that changes text direction";
        return fieldProblem("direction-mark", detail, field);
    }

    private static String label(String field) {
        return switch (field) {
            case "exampleWord" -> "example word";
            case "exampleWritten" -> "example word as written";
            case "exampleSaid" -> "sound of the example word";
            default -> field;
        };
    }

    private static ResponseEntity<Object> fieldProblem(String error, String detail, String field) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(new FieldProblem(error, detail, field));
    }

    static ResponseEntity<Object> unprocessable(String error, String detail) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, error, detail);
    }

    private static ResponseEntity<Object> problem(HttpStatus status, String error, String detail) {
        return ResponseEntity.status(status).body(new Problem(error, detail));
    }
}
