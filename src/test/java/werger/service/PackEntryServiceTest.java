package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.ListedLanguage;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class PackEntryServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
    private static final User SPEAKER = user(Role.CONTRIBUTOR);
    private static final User OTHER = user(Role.CONTRIBUTOR);
    private static final User MAINTAINER = user(Role.MAINTAINER);

    /** In memory; the SQL and the races are proven against Postgres in the integration tests. */
    private static final class StubEntries extends PackEntryRepo {
        final Map<UUID, EntryView> rows = new LinkedHashMap<>();
        final Set<String> languages = new LinkedHashSet<>(List.of("kmr"));
        final Set<UUID> accepted = new LinkedHashSet<>();
        final Set<UUID> speakers = new LinkedHashSet<>();
        final Set<UUID> purged = new LinkedHashSet<>();
        final Map<UUID, UUID> standIns = new LinkedHashMap<>();
        RuntimeException failure;

        StubEntries() {
            super(new JdbcTemplate());
        }

        @Override
        public boolean hasTerms(UUID user) {
            return accepted.contains(user);
        }

        @Override
        public Optional<Contributor> terms(UUID user) {
            return accepted.contains(user)
                    ? Optional.of(new Contributor(user, "my own speech", new Credit.None()))
                    : Optional.empty();
        }

        @Override
        public List<ListedLanguage> languages(UUID user) {
            return List.of(new ListedLanguage("kmr", "Kurmanji", speakers.contains(user)));
        }

        @Override
        public boolean saveTerms(UUID user, String sources, Credit credit) {
            if (purged.contains(user)) {
                return false;
            }
            accepted.add(user);
            return true;
        }

        @Override
        public List<String> languagesOf(UUID user) {
            return List.of("kmr");
        }

        @Override
        public boolean createLanguage(Language language, UUID creator) {
            return languages.add(language.code());
        }

        @Override
        public boolean lockLanguage(String code) {
            return languages.contains(code);
        }

        @Override
        public boolean hasSpeaker(String language) {
            return !speakers.isEmpty();
        }

        @Override
        public boolean isSpeaker(String language, UUID user) {
            return speakers.contains(user);
        }

        @Override
        public boolean addSpeaker(String language, UUID user) {
            return speakers.add(user);
        }

        @Override
        public Optional<UUID> landedBehind(UUID id) {
            return rows.get(id).status() == PackEntryStatus.LANDED
                    ? Optional.of(id)
                    : Optional.ofNullable(standIns.get(id));
        }

        @Override
        public void standFor(UUID id, UUID landed) {
            standIns.put(id, landed);
        }

        @Override
        public void recordReplacement(UUID id, UUID replaced) {
            // Only the publisher reads it.
        }

        @Override
        public boolean restoreLanded(UUID standIn) {
            UUID landedId = standIns.get(standIn);
            if (landedId == null) {
                return true;
            }
            String key = key(rows.get(landedId).entry());
            if (rows.values().stream()
                    .anyMatch(row -> row.status() != PackEntryStatus.SUPERSEDED
                            && key(row.entry()).equals(key))) {
                return false;
            }
            set(landedId, PackEntryStatus.LANDED);
            standIns.remove(standIn);
            return true;
        }

        @Override
        public Optional<UUID> holderOfLandedKey(UUID standIn) {
            UUID landedId = standIns.get(standIn);
            if (landedId == null) {
                return Optional.empty();
            }
            String key = key(rows.get(landedId).entry());
            return rows.values().stream()
                    .filter(row -> row.status() != PackEntryStatus.SUPERSEDED
                            && key(row.entry()).equals(key))
                    .map(row -> row.entry().id())
                    .findFirst();
        }

        @Override
        public boolean insertIfFree(PackEntry entry) {
            boolean taken = rows.values().stream()
                    .anyMatch(row -> row.status() != PackEntryStatus.SUPERSEDED
                            && row.entry().language().equals(entry.language())
                            && key(row.entry()).equals(key(entry)));
            if (!taken) {
                rows.put(entry.id(), new EntryView(entry, PackEntryStatus.PENDING_REVIEW));
            }
            return !taken;
        }

        @Override
        public Optional<EntryView> find(UUID id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public List<EntryView> list(String language) {
            return List.copyOf(rows.values());
        }

        @Override
        public boolean supersede(UUID id) {
            if (failure != null) {
                throw failure;
            }
            return move(id, Set.of(PackEntryStatus.SUPERSEDED));
        }

        @Override
        public boolean withdraw(UUID id) {
            return !landed.contains(id) && move(id, Set.of(PackEntryStatus.SUPERSEDED, PackEntryStatus.LANDED));
        }

        final Map<UUID, Integer> rounds = new LinkedHashMap<>();
        final Set<UUID> landed = new LinkedHashSet<>();

        @Override
        public Optional<ReviewState> reviewState(UUID id) {
            return find(id).map(view ->
                    new ReviewState(view.status(), Optional.empty(), rounds.getOrDefault(id, 1), landed.contains(id)));
        }

        void set(UUID id, PackEntryStatus status) {
            rows.put(id, new EntryView(rows.get(id).entry(), status));
        }

        private boolean move(UUID id, Set<PackEntryStatus> blocked) {
            if (blocked.contains(rows.get(id).status())) {
                return false;
            }
            set(id, PackEntryStatus.SUPERSEDED);
            return true;
        }

        private static String key(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Sound sound -> "sound " + sound.symbol();
                case PackEntry.Spelling spelling -> "spelling " + spelling.letters();
            };
        }
    }

    private final StubEntries entries = new StubEntries();
    private final PackEntryService service =
            new PackEntryService(entries, NoTransactions.accounts(), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void accepting_the_terms_asks_for_a_pack_run_in_the_languages_of_the_person() {
        List<String> runs = new java.util.ArrayList<>();
        var announcing =
                new PackEntryService(entries, NoTransactions.accounts(), Clock.fixed(NOW, ZoneOffset.UTC), runs::add);

        announcing.acceptTerms(SPEAKER, "my own speech", new Credit.None());

        assertThat(runs).containsExactly("kmr");
    }

    @Test
    void a_language_name_with_an_email_address_is_refused_and_not_stored() {
        assertThat(service.addLanguage(SPEAKER, new Language("qaa", "ask me@example.org")))
                .isEqualTo(Result.err(new EntryError.EmailAddress("name")));
        assertThat(entries.languages).doesNotContain("qaa");
        assertThat(service.addLanguage(SPEAKER, new Language("qaa", "Example"))).isInstanceOf(Result.Ok.class);
    }

    @Test
    void theTermsAndTheLanguagesAreReadForTheCaller() {
        User stranger = user(Role.CONTRIBUTOR);
        entries.speakers.add(SPEAKER.id());

        assertThat(service.terms(SPEAKER)).map(Contributor::user).contains(SPEAKER.id());
        assertThat(service.terms(stranger)).isEmpty();
        assertThat(service.languages(SPEAKER))
                .extracting(ListedLanguage::speaker)
                .containsExactly(true);
        assertThat(service.languages(stranger))
                .extracting(ListedLanguage::speaker)
                .containsExactly(false);
    }

    @BeforeEach
    void acceptTerms() {
        List.of(SPEAKER, OTHER, MAINTAINER)
                .forEach(user -> service.acceptTerms(user, "my own speech", new Credit.None()));
    }

    private static User user(Role role) {
        return new User(
                UUID.randomUUID(),
                "subject",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private static PackEntry spelling(String language, String letters) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                letters,
                List.of("t͡ʃ"),
                "çav",
                List.of("t͡ʃ", "a", "v"));
    }

    private PackEntry saved(User by, String letters) {
        return switch (service.save(by, spelling("kmr", letters))) {
            case Result.Ok<EntryError, PackEntry>(PackEntry entry) -> entry;
            case Result.Err<EntryError, PackEntry>(EntryError error) -> throw new AssertionError(error.toString());
        };
    }

    private PackEntryStatus status(PackEntry entry) {
        return entries.rows.get(entry.id()).status();
    }

    @Test
    void save_stamps_the_submitter_and_the_clock() {
        PackEntry entry = saved(SPEAKER, "ç");

        assertThat(entry.submitter()).isEqualTo(SPEAKER.id());
        assertThat(entry.submittedAt()).isEqualTo(NOW);
        assertThat(status(entry)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void terms_of_a_purged_account_are_refused() {
        entries.purged.add(SPEAKER.id());

        var result = service.acceptTerms(SPEAKER, "my own speech", new Credit.Named("Rojda"));

        assertThat(result).isEqualTo(Result.err(new EntryError.NotActive()));
    }

    @Test
    void save_without_terms_is_refused() {
        var result = service.save(user(Role.CONTRIBUTOR), spelling("kmr", "ç"));

        assertThat(result).isEqualTo(Result.err(new EntryError.TermsMissing()));
        assertThat(entries.rows).isEmpty();
    }

    @Test
    void save_for_an_unknown_language_is_not_found() {
        assertThat(service.save(SPEAKER, spelling("zzz", "ç"))).isEqualTo(Result.err(new EntryError.NotFound()));
    }

    @Test
    void second_entry_for_the_same_letters_is_a_conflict() {
        saved(SPEAKER, "ç");

        var result = service.save(MAINTAINER, spelling("kmr", " " + Normalizer.normalize("ç", Normalizer.Form.NFD)));

        assertThat(result).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(entries.rows).hasSize(1);
    }

    @Test
    void only_the_first_entry_of_a_language_makes_a_speaker() {
        saved(SPEAKER, "ç");
        saved(MAINTAINER, "ş");

        assertThat(entries.speakers).containsExactly(SPEAKER.id());
    }

    @Test
    void a_language_with_a_speaker_takes_entries_only_from_its_speakers_and_maintainers() {
        saved(SPEAKER, "ç");

        assertThat(service.save(OTHER, spelling("kmr", "ş"))).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(entries.rows).hasSize(1);
        entries.speakers.add(OTHER.id());
        assertThat(service.save(OTHER, spelling("kmr", "ş"))).isInstanceOf(Result.Ok.class);
    }

    @Test
    void withdrawing_a_change_of_a_change_restores_the_landed_entry() {
        PackEntry landed = saved(SPEAKER, "ç");
        entries.set(landed.id(), PackEntryStatus.LANDED);
        PackEntry first = replaced(landed, "ş");
        PackEntry second = replaced(first, "ê");

        assertThat(service.withdraw(SPEAKER, second.id())).isInstanceOf(Result.Ok.class);

        assertThat(status(landed)).isEqualTo(PackEntryStatus.LANDED);
        assertThat(status(second)).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    @Test
    void a_change_is_not_withdrawn_while_another_entry_holds_the_landed_letters() {
        PackEntry landed = saved(SPEAKER, "ç");
        entries.set(landed.id(), PackEntryStatus.LANDED);
        PackEntry change = replaced(landed, "ş");
        PackEntry holder = saved(SPEAKER, "ç");

        assertThat(service.withdraw(SPEAKER, change.id())).isEqualTo(Result.err(new EntryError.KeyTaken(holder.id())));
        assertThat(status(landed)).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    @Test
    void a_change_that_loses_a_lock_is_a_conflict() {
        PackEntry old = saved(SPEAKER, "ç");
        entries.failure = new CannotAcquireLockException("deadlock detected");

        assertThat(service.replace(SPEAKER, old.id(), spelling("kmr", "ş")))
                .isEqualTo(Result.err(new EntryError.Conflict()));
    }

    private static PackEntry soundWith(String exampleWord) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "a",
                SoundClass.VOWEL,
                exampleWord);
    }

    private static PackEntry spellingWith(String letters, String exampleWritten) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                letters,
                List.of("a"),
                exampleWritten,
                List.of("a"));
    }

    private static PackEntry said(List<String> sounds, List<String> exampleSaid) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "a",
                sounds,
                "word",
                exampleSaid);
    }

    private static PackEntry symbol(String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                symbol,
                SoundClass.VOWEL,
                "word");
    }

    private static final List<PackEntry> HOLDING_AN_ADDRESS = List.of(
            spellingWith("me@example.org", "word"),
            spellingWith("a", "ask me@example.org now"),
            soundWith("(me@example.org)"),
            symbol("me@example.org"),
            said(List.of("me", "@", "example.org"), List.of("a")),
            said(List.of("a"), List.of("me@example.org")));

    @Test
    void a_new_entry_with_an_email_address_is_refused() {
        List<String> fields = List.of("letters", "exampleWritten", "exampleWord", "symbol", "sounds", "exampleSaid");
        for (int i = 0; i < fields.size(); i++) {
            assertThat(service.save(SPEAKER, HOLDING_AN_ADDRESS.get(i)))
                    .isEqualTo(Result.err(new EntryError.EmailAddress(fields.get(i))));
        }
        assertThat(entries.rows).isEmpty();
    }

    @Test
    void an_address_in_a_note_is_refused_and_the_field_is_named() {
        PackEntry noted = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.of("write me@example.org"),
                "a",
                SoundClass.VOWEL,
                "word");

        assertThat(service.save(SPEAKER, noted)).isEqualTo(Result.err(new EntryError.EmailAddress("note")));
    }

    @Test
    void an_address_in_the_terms_is_refused_and_the_field_is_named() {
        assertThat(service.acceptTerms(SPEAKER, "ask me@example.org", new Credit.None()))
                .isEqualTo(Result.err(new EntryError.EmailAddress("sources")));
        assertThat(service.acceptTerms(SPEAKER, "my own speech", new Credit.Named("me@example.org")))
                .isEqualTo(Result.err(new EntryError.EmailAddress("creditText")));
        assertThat(service.acceptTerms(SPEAKER, "my own speech", new Credit.Alias("me@example.org")))
                .isEqualTo(Result.err(new EntryError.EmailAddress("creditText")));
    }

    @Test
    void a_change_that_adds_an_email_address_is_refused() {
        PackEntry old = saved(SPEAKER, "a");

        assertThat(service.replace(SPEAKER, old.id(), spellingWith("a", "me@example.org")))
                .isEqualTo(Result.err(new EntryError.EmailAddress("exampleWritten")));
        assertThat(status(old)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(entries.rows).hasSize(1);
    }

    @Test
    void an_at_sign_that_makes_no_address_is_accepted() {
        assertThat(service.save(SPEAKER, spellingWith("@", "look @ this@"))).isInstanceOf(Result.Ok.class);
        assertThat(service.save(SPEAKER, soundWith("@name"))).isInstanceOf(Result.Ok.class);
    }

    @Test
    void an_at_sign_used_as_a_letter_is_accepted() {
        assertThat(service.save(SPEAKER, spellingWith("tod@s", "a@b."))).isInstanceOf(Result.Ok.class);
    }

    private PackEntry replaced(PackEntry old, String letters) {
        return switch (service.replace(SPEAKER, old.id(), spelling("kmr", letters))) {
            case Result.Ok<EntryError, PackEntry>(PackEntry entry) -> entry;
            case Result.Err<EntryError, PackEntry>(EntryError error) -> throw new AssertionError(error.toString());
        };
    }

    @Test
    void replace_supersedes_the_old_entry() {
        PackEntry old = saved(SPEAKER, "ç");

        var result = service.replace(SPEAKER, old.id(), spelling("kmr", "ç"));

        assertThat(result).isInstanceOf(Result.Ok.class);
        assertThat(status(old)).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(entries.rows.values())
                .filteredOn(row -> row.status() == PackEntryStatus.PENDING_REVIEW)
                .singleElement()
                .satisfies(row -> assertThat(row.entry().id()).isNotEqualTo(old.id()));
    }

    @Test
    void replacing_without_terms_or_an_unknown_entry_or_another_language_is_refused() {
        PackEntry old = saved(SPEAKER, "ç");

        assertThat(service.replace(user(Role.CONTRIBUTOR), old.id(), spelling("kmr", "ç")))
                .isEqualTo(Result.err(new EntryError.TermsMissing()));
        assertThat(service.replace(SPEAKER, UUID.randomUUID(), spelling("kmr", "ç")))
                .isEqualTo(Result.err(new EntryError.NotFound()));
        assertThat(service.replace(SPEAKER, old.id(), spelling("abc", "ç")))
                .isEqualTo(Result.err(new EntryError.NotFound()));
        assertThat(status(old)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void replacing_onto_letters_another_entry_holds_is_a_conflict() {
        PackEntry old = saved(SPEAKER, "ç");
        saved(SPEAKER, "ş");

        assertThat(service.replace(SPEAKER, old.id(), spelling("kmr", "ş")))
                .isEqualTo(Result.err(new EntryError.Conflict()));
    }

    @Test
    void only_the_submitter_or_a_maintainer_replaces() {
        PackEntry old = saved(SPEAKER, "ç");

        assertThat(service.replace(OTHER, old.id(), spelling("kmr", "ç")))
                .isEqualTo(Result.err(new EntryError.NotYours()));
        assertThat(service.replace(MAINTAINER, old.id(), spelling("kmr", "ç"))).isInstanceOf(Result.Ok.class);
    }

    @Test
    void only_the_submitter_or_a_maintainer_withdraws() {
        PackEntry first = saved(SPEAKER, "ç");
        PackEntry second = saved(SPEAKER, "ş");

        assertThat(service.withdraw(OTHER, first.id())).isEqualTo(Result.err(new EntryError.NotYours()));
        assertThat(status(first)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(service.withdraw(SPEAKER, first.id())).isInstanceOf(Result.Ok.class);
        assertThat(service.withdraw(MAINTAINER, second.id())).isInstanceOf(Result.Ok.class);
        assertThat(status(first)).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(status(second)).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(service.withdraw(SPEAKER, UUID.randomUUID())).isEqualTo(Result.err(new EntryError.NotFound()));
    }

    private PackEntryService checking(LandingCheck landing) {
        return checking(landing, _ -> Optional.of(false));
    }

    private PackEntryService checking(LandingCheck landing, HandCheck byHand) {
        return new PackEntryService(
                entries, NoTransactions.accounts(), Clock.fixed(NOW, ZoneOffset.UTC), language -> {}, landing, byHand);
    }

    @Test
    void an_entry_that_a_hand_edited_file_holds_or_may_hold_is_not_withdrawn() {
        PackEntry waiting = saved(SPEAKER, "ç");
        entries.set(waiting.id(), PackEntryStatus.APPROVED);

        assertThat(checking(_ -> true, _ -> Optional.of(true)).withdraw(SPEAKER, waiting.id()))
                .isEqualTo(Result.err(new EntryError.HeldByHand()));
        assertThat(checking(_ -> true, _ -> Optional.empty()).withdraw(SPEAKER, waiting.id()))
                .isEqualTo(Result.err(new EntryError.PackUnchecked()));
    }

    @Test
    void an_entry_never_confirmed_is_withdrawn_without_asking_edeng() {
        PackEntry waiting = saved(SPEAKER, "ç");

        var result = checking(language -> {
                    throw new AssertionError("no pull request ever held this entry");
                })
                .withdraw(SPEAKER, waiting.id());

        assertThat(result).isInstanceOf(Result.Ok.class);
    }

    @Test
    void a_rejected_first_round_entry_that_is_listed_by_hand_is_withdrawn() {
        var sound = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "a",
                SoundClass.VOWEL,
                "av");
        service.save(SPEAKER, sound);
        UUID soundId = entries.rows.keySet().iterator().next();
        PackEntry spelling = saved(SPEAKER, "ç");
        entries.set(soundId, PackEntryStatus.REJECTED);
        entries.set(spelling.id(), PackEntryStatus.REJECTED);
        PackEntryService listedByHand = checking(
                language -> {
                    throw new AssertionError("no pull request ever held this entry");
                },
                _ -> Optional.of(true));

        for (UUID id : List.of(soundId, spelling.id())) {
            assertThat(listedByHand.withdraw(SPEAKER, id)).isInstanceOf(Result.Ok.class);
        }
    }

    @Test
    void a_rejected_second_round_entry_is_still_refused_while_it_is_listed_by_hand() {
        PackEntry rejected = saved(SPEAKER, "ç");
        entries.set(rejected.id(), PackEntryStatus.REJECTED);
        entries.rounds.put(rejected.id(), 2);

        assertThat(checking(_ -> true, _ -> Optional.of(true)).withdraw(SPEAKER, rejected.id()))
                .isEqualTo(Result.err(new EntryError.HeldByHand()));
    }

    @Test
    void a_confirmed_or_reopened_entry_is_not_withdrawn_while_edeng_cannot_be_checked() {
        PackEntry approved = saved(SPEAKER, "ç");
        entries.set(approved.id(), PackEntryStatus.APPROVED);
        PackEntry reopened = saved(SPEAKER, "ş");
        entries.rounds.put(reopened.id(), 2);
        List<String> asked = new java.util.ArrayList<>();
        PackEntryService unchecked = checking(language -> {
            asked.add(language);
            return false;
        });

        for (PackEntry entry : List.of(approved, reopened)) {
            assertThat(unchecked.withdraw(SPEAKER, entry.id())).isEqualTo(Result.err(new EntryError.PackUnchecked()));
        }

        assertThat(asked).containsExactly("kmr", "kmr");
        assertThat(status(approved)).isEqualTo(PackEntryStatus.APPROVED);
        assertThat(status(reopened)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void a_withdrawn_or_landed_entry_is_refused_without_asking_edeng() {
        PackEntry withdrawn = saved(SPEAKER, "ç");
        entries.set(withdrawn.id(), PackEntryStatus.SUPERSEDED);
        PackEntry landed = saved(SPEAKER, "ş");
        entries.set(landed.id(), PackEntryStatus.LANDED);
        entries.landed.add(landed.id());
        PackEntry reopened = saved(SPEAKER, "ê");
        entries.rounds.put(reopened.id(), 2);
        entries.landed.add(reopened.id());
        PackEntryService unasked = checking(language -> {
            throw new AssertionError("nothing left to check");
        });

        for (PackEntry entry : List.of(withdrawn, landed, reopened)) {
            assertThat(unasked.withdraw(SPEAKER, entry.id())).isEqualTo(Result.err(new EntryError.Conflict()));
        }
    }

    @Test
    void landed_entry_is_replaced_not_deleted() {
        PackEntry landed = saved(SPEAKER, "ç");
        entries.set(landed.id(), PackEntryStatus.LANDED);

        assertThat(service.withdraw(SPEAKER, landed.id())).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(status(landed)).isEqualTo(PackEntryStatus.LANDED);
        assertThat(service.replace(SPEAKER, landed.id(), spelling("kmr", "ç"))).isInstanceOf(Result.Ok.class);
        assertThat(entries.rows).containsKey(landed.id()).hasSize(2);
    }

    @Test
    void sound_references_take_the_same_form_as_sound_keys() {
        String typed = " " + Normalizer.normalize("ê", Normalizer.Form.NFD) + " ";
        var sound = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                typed,
                SoundClass.VOWEL,
                typed);
        var spelling = new PackEntry.Spelling(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                typed,
                List.of(typed),
                typed,
                List.of(typed));

        service.save(SPEAKER, sound);
        service.save(SPEAKER, spelling);

        assertThat(entries.rows.values())
                .extracting(EntryView::entry)
                .satisfiesExactly(
                        entry -> assertThat(entry).isInstanceOfSatisfying(PackEntry.Sound.class, stored -> {
                            assertThat(stored.symbol()).isEqualTo("ê");
                            assertThat(stored.exampleWord()).isEqualTo("ê");
                        }),
                        entry -> assertThat(entry).isInstanceOfSatisfying(PackEntry.Spelling.class, stored -> {
                            assertThat(stored.sounds()).containsExactly("ê");
                            assertThat(stored.exampleWritten()).isEqualTo("ê");
                            assertThat(stored.exampleSaid()).containsExactly("ê");
                        }));
    }

    @Test
    void a_change_cannot_switch_kind() {
        PackEntry old = saved(SPEAKER, "ç");
        var sound = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "ç",
                SoundClass.CONSONANT,
                "çav");

        assertThat(service.replace(SPEAKER, old.id(), sound)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(status(old)).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(entries.rows).hasSize(1);
    }

    @Test
    void a_language_code_is_added_once() {
        Language language = new Language("qaa", "Example");

        assertThat(service.addLanguage(SPEAKER, language)).isEqualTo(Result.ok(language));
        assertThat(service.addLanguage(OTHER, language)).isEqualTo(Result.err(new EntryError.Conflict()));
    }
}
