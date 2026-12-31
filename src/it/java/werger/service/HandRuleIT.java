package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import werger.adapters.db.AdvisoryPackLock;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.Credit;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/** What a run over a word file lists for a maintainer to add by hand. */
class HandRuleIT {
    private static final String MANIFEST = "# by hand\n[inventory]\nvowels = [\"a\", \"e\"]\nconsonants = [\"m\"]\n";
    private static final String WORDS = WordFile.HEADER + "om\t/m/\t\n";
    private static final SourceError DOWN = new SourceError.Transient("down");

    private static final class HandWritten implements PackTarget {
        String manifest = MANIFEST;
        Optional<String> words = Optional.of(WordFile.HEADER);
        final AtomicReference<String> proposed = new AtomicReference<>();
        final AtomicReference<String> described = new AtomicReference<>("");
        Optional<String> unreadable = Optional.empty();

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            if (unreadable.equals(Optional.of("language.toml"))) {
                return Result.err(DOWN);
            }
            return Result.ok(new Snapshot(Optional.of(manifest), "main-sha", "drafts/x/language.toml"));
        }

        @Override
        public Result<SourceError, Snapshot> beside(Snapshot pack, String name) {
            if (unreadable.equals(Optional.of(name))) {
                return Result.err(DOWN);
            }
            Optional<String> content = name.equals(WordFile.NAME) ? words : Optional.empty();
            return Result.ok(new Snapshot(content, pack.revision(), "drafts/x/" + name));
        }

        @Override
        public Result<SourceError, URI> propose(
                String language, Snapshot base, String file, String description, BooleanSupplier held) {
            proposed.set(file);
            described.set(description);
            return Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/3"));
        }

        @Override
        public Result<SourceError, Void> withdraw(String language, BooleanSupplier held) {
            return Result.ok(null);
        }

        void merge() {
            words = Optional.of(proposed.get());
        }
    }

    private final HandWritten target = new HandWritten();
    private ItFixture fixture;
    private PackEntryRepo entries;
    private HandRuleRepo rules;
    private PackEntryService service;
    private PackPublisher publisher;
    private HandRuleService handRules;
    private UUID submitter;
    private User author;
    private String language;

    @BeforeEach
    void open() {
        fixture = ItFixture.open("handrule");
        entries = new PackEntryRepo(fixture.jdbc());
        rules = new HandRuleRepo(fixture.jdbc());
        AccountGuard accounts = new AccountGuard(new UserRepo(fixture.jdbc()), fixture.transactions());
        service = new PackEntryService(entries, accounts, Clock.systemUTC());
        handRules = new HandRuleService(rules, entries, accounts);
        publisher = new PackPublisher(
                entries,
                rules,
                target,
                fixture.transactions(),
                new AdvisoryPackLock(fixture.pool(), Duration.ofSeconds(10)));
        submitter = fixture.newUser();
        language = newCode();
        author = account(submitter, Role.CONTRIBUTOR);
        service.acceptTerms(author, "my own speech", new Credit.None());
        entries.addSpeaker(language, submitter);
    }

    @AfterEach
    void close() {
        if (fixture != null) {
            fixture.close();
        }
    }

    private String newCode() {
        while (true) {
            String code = UUID.randomUUID()
                    .toString()
                    .chars()
                    .limit(3)
                    .map(digit -> 'a' + Character.digit(digit, 16))
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                    .toString();
            int created = fixture.jdbc()
                    .update(
                            "insert into languages (code, name, base_voice, created_by) values (?, 'It', 'a-voice', ?)"
                                    + " on conflict (code) do nothing",
                            code,
                            submitter);
            if (created == 1) {
                return code;
            }
        }
    }

    private static User account(UUID id, Role role) {
        return new User(
                id, "unused", role, UserStatus.ACTIVE, ZoneId.of("UTC"), Optional.empty(), Optional.empty(), false);
    }

    private User maintainer() {
        return account(fixture.newUser(), Role.MAINTAINER);
    }

    private PackEntry.Sound sound(String symbol, SoundClass soundClass, String word) {
        return new PackEntry.Sound(
                UUID.randomUUID(), language, submitter, Instant.now(), Optional.empty(), symbol, soundClass, word);
    }

    /** A spelling of one sound whose word is {@code written}; its row in the word file does not name the letters. */
    private PackEntry.Spelling spelling(String letters, String sound, String written) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                letters,
                List.of(sound),
                written,
                List.of(sound));
    }

    /** A spelling whose word the file already holds, so a run over it proposes nothing. */
    private PackEntry.Spelling filed() {
        target.words = Optional.of(WORDS);
        return spelling("x", "m", "om");
    }

    private PackEntry saved(PackEntry draft) {
        return service.save(author, draft).fold(error -> null, entry -> entry);
    }

    private PackEntry replaced(PackEntry old, PackEntry draft) {
        return service.replace(author, old.id(), draft).fold(error -> null, entry -> entry);
    }

    private PackEntry approved(PackEntry entry) {
        assertThat(service.override(maintainer(), entry.id())).isInstanceOf(Result.Ok.class);
        return entry;
    }

    private void reject(PackEntry entry) {
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);
        assertThat(service.review(
                        account(reviewer, Role.CONTRIBUTOR), entry.id(), ReviewVerdict.REJECTED, Optional.empty()))
                .isInstanceOf(Result.Ok.class);
    }

    private void publish() {
        assertThat(publisher.publish(language)).isInstanceOf(Result.Ok.class);
    }

    private void publishUpToDate() {
        assertThat(publisher.publish(language)).isEqualTo(Result.ok(new PackPublication.UpToDate()));
    }

    private List<HandRule> waiting() {
        return rules.waiting().stream()
                .filter(listed -> listed.language().equals(language))
                .map(ListedHandRule::rule)
                .toList();
    }

    private List<HandRule> confirmed() {
        return rules.stored(language).stream()
                .map(ListedHandRule::rule)
                .filter(rule -> !waiting().contains(rule))
                .toList();
    }

    private void confirmAll() {
        User maintainer = maintainer();
        rules.stored(language)
                .forEach(rule ->
                        assertThat(handRules.confirm(maintainer, rule.id())).isEqualTo(Result.ok(null)));
    }

    private static final HandRule X_IS_M = new HandRule.Letters("x", List.of("m"));
    private static final HandRule SH = new HandRule.Phoneme("ʃ", SoundClass.CONSONANT);

    @Test
    void a_sound_alone_is_listed_although_the_word_file_does_not_change() {
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));

        publishUpToDate();

        assertThat(waiting()).containsExactly(SH);
    }

    @Test
    void a_letter_rule_alone_is_listed_although_the_word_file_does_not_change() {
        approved(saved(filed()));

        publishUpToDate();

        assertThat(waiting()).containsExactly(X_IS_M);
    }

    @Test
    void a_sound_of_the_inventory_is_listed_only_with_the_other_class() {
        approved(saved(sound("a", SoundClass.VOWEL, "av")));
        approved(saved(sound("m", SoundClass.VOWEL, "mam")));

        publishUpToDate();

        assertThat(waiting()).containsExactly(new HandRule.Phoneme("m", SoundClass.VOWEL));
    }

    private static final String MANIFEST_WITH_SH = MANIFEST.replace("[\"m\"]", "[\"m\", \"ʃ\"]");

    private void rejectTwiceAndChangeTheWordFile(PackEntry entry) {
        reject(entry);
        reject(entry);
        approved(saved(spelling("y", "a", "ab")));
        publish();
    }

    @Test
    void a_sound_found_in_the_inventory_is_listed_for_removal_when_its_entry_goes() {
        PackEntry sh = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();
        target.manifest = MANIFEST_WITH_SH;
        publishUpToDate();
        assertThat(waiting()).isEmpty();
        assertThat(handRules.waitingFor(language)).isEmpty();

        rejectTwiceAndChangeTheWordFile(sh);

        assertThat(target.described.get()).contains("\nconsonant ʃ");
    }

    @Test
    void a_sound_the_inventory_held_before_werger_asked_is_never_listed() {
        target.manifest = MANIFEST_WITH_SH;
        PackEntry sh = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();

        rejectTwiceAndChangeTheWordFile(sh);

        assertThat(target.described.get()).isNotEmpty().doesNotContain("consonant ʃ");
    }

    @Test
    void a_found_sound_that_leaves_the_inventory_waits_again() {
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();
        target.manifest = MANIFEST_WITH_SH;
        publishUpToDate();
        target.manifest = MANIFEST;

        publishUpToDate();

        assertThat(waiting()).containsExactly(SH);
    }

    @Test
    void a_found_rule_does_not_wait_again_for_another_rule_with_the_same_key() {
        rules.add(language, SH);
        rules.add(language, X_IS_M);
        rules.stored(language).forEach(listed -> rules.markFound(listed.id()));
        HandRule vowel = new HandRule.Phoneme("ʃ", SoundClass.VOWEL);
        HandRule otherSound = new HandRule.Letters("x", List.of("a"));

        rules.add(language, vowel);
        rules.add(language, otherSound);

        assertThat(waiting()).containsExactlyInAnyOrder(vowel, otherSound);
    }

    @Test
    void a_confirmed_sound_that_reaches_the_inventory_stays_stored_and_does_not_wait() {
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();
        confirmAll();
        target.manifest = MANIFEST_WITH_SH;

        publishUpToDate();

        assertThat(waiting()).isEmpty();
        assertThat(rules.stored(language)).extracting(ListedHandRule::rule).containsExactly(SH);
    }

    @Test
    void a_confirmed_rule_stays_confirmed_over_the_next_run() {
        approved(saved(filed()));
        publishUpToDate();
        confirmAll();

        publishUpToDate();

        assertThat(confirmed()).containsExactly(X_IS_M);
        assertThat(waiting()).isEmpty();
    }

    @Test
    void an_edit_of_the_sounds_makes_a_new_waiting_rule() {
        PackEntry old = approved(saved(filed()));
        publishUpToDate();
        confirmAll();

        approved(replaced(old, spelling("x", "a", "om")));
        publish();

        assertThat(waiting()).containsExactly(new HandRule.Letters("x", List.of("a")));
    }

    @Test
    void a_rule_that_leaves_the_pack_and_returns_waits_again() {
        PackEntry first = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();
        confirmAll();
        assertThat(service.withdraw(author, first.id())).isInstanceOf(Result.Ok.class);
        publishUpToDate();
        assertThat(rules.stored(language)).isEmpty();

        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publishUpToDate();

        assertThat(waiting()).containsExactly(SH);
    }

    private void assertEditKeepsTheConfirmation(PackEntry old, PackEntry edit, HandRule rule) {
        publish();
        confirmAll();
        PackEntry change = replaced(old, edit);

        publish();
        assertThat(confirmed()).containsExactly(rule);
        assertThat(waiting()).isEmpty();
        approved(change);
        publish();

        assertThat(confirmed()).containsExactly(rule);
        assertThat(waiting()).isEmpty();
    }

    @Test
    void an_edit_of_only_the_example_of_a_sound_keeps_the_confirmation() {
        PackEntry old = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));

        assertEditKeepsTheConfirmation(old, sound("ʃ", SoundClass.CONSONANT, "shin"), SH);
    }

    @Test
    void an_edit_of_only_the_example_of_a_word_not_landed_keeps_the_confirmation() {
        PackEntry old = approved(saved(spelling("x", "m", "xo")));

        assertEditKeepsTheConfirmation(old, spelling("x", "m", "xa"), X_IS_M);
        assertThat(entries.find(old.id()).orElseThrow().status()).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    private void assertDroppedChangeRemovesTheRule(PackEntry old, PackEntry edit, HandRule rule, boolean rejected) {
        publish();
        confirmAll();
        PackEntry change = replaced(old, edit);
        publish();
        if (rejected) {
            reject(change);
        } else {
            assertThat(service.withdraw(author, change.id())).isInstanceOf(Result.Ok.class);
        }

        publish();
        assertThat(rules.stored(language)).isEmpty();
        approved(saved(copy(edit)));
        publish();

        assertThat(waiting()).containsExactly(rule);
    }

    private PackEntry copy(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound s -> sound(s.symbol(), s.soundClass(), s.exampleWord());
            case PackEntry.Spelling s -> spelling(s.letters(), s.sounds().getFirst(), s.exampleWritten());
        };
    }

    @Test
    void a_rejected_edit_of_a_sound_takes_the_rule_off_the_list() {
        PackEntry old = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));

        assertDroppedChangeRemovesTheRule(old, sound("ʃ", SoundClass.CONSONANT, "shin"), SH, true);
    }

    @Test
    void a_withdrawn_edit_of_a_word_not_landed_takes_the_rule_off_the_list() {
        PackEntry old = approved(saved(spelling("x", "m", "xo")));

        assertDroppedChangeRemovesTheRule(old, spelling("x", "m", "xa"), X_IS_M, false);
    }

    @Test
    void an_unconfirmed_rule_leaves_while_its_edit_waits_and_returns_with_the_approval() {
        PackEntry old = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publish();
        PackEntry change = replaced(old, sound("ʃ", SoundClass.CONSONANT, "shin"));

        publish();
        assertThat(rules.stored(language)).isEmpty();
        approved(change);
        publish();

        assertThat(waiting()).containsExactly(SH);
    }

    @Test
    void a_pending_entry_lists_nothing() {
        saved(sound("ʃ", SoundClass.CONSONANT, "shev"));

        publishUpToDate();

        assertThat(rules.stored(language)).isEmpty();
    }

    @Test
    void a_landed_rule_whose_change_is_open_survives_although_another_entry_takes_its_word() {
        PackEntry old = approved(saved(filed()));
        publishUpToDate();
        confirmAll();
        replaced(old, spelling("z", "m", "oz"));
        approved(saved(spelling("y", "m", "om")));

        publish();

        assertThat(confirmed()).containsExactly(X_IS_M);
        assertThat(waiting()).containsExactly(new HandRule.Letters("y", List.of("m")));
    }

    private UUID idOf(HandRule rule) {
        rules.add(language, rule);
        return rules.stored(language).stream()
                .filter(listed -> listed.rule().equals(rule))
                .map(ListedHandRule::id)
                .findFirst()
                .orElseThrow();
    }

    @Test
    void a_spelling_with_a_sound_the_inventory_lacks_is_listed_once_the_sound_is_added() {
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        approved(saved(spelling("x", "ʃ", "xo")));
        publishUpToDate();
        assertThat(waiting()).containsExactly(SH);
        target.manifest = MANIFEST.replace("[\"m\"]", "[\"m\", \"ʃ\"]");

        publish();

        assertThat(waiting()).containsExactly(new HandRule.Letters("x", List.of("ʃ")));
    }

    @Test
    void of_two_spellings_of_one_word_only_the_newer_one_has_a_rule() {
        approved(saved(spelling("x", "m", "xo")));
        approved(saved(spelling("y", "m", "xo")));

        publish();

        assertThat(waiting()).containsExactly(new HandRule.Letters("y", List.of("m")));
    }

    @Test
    void a_rejected_entry_that_is_still_landed_has_no_rule() {
        PackEntry x = approved(saved(filed()));
        publishUpToDate();
        assertThat(waiting()).containsExactly(X_IS_M);
        confirmAll();
        reject(x);
        reject(x);
        replaced(x, spelling("x", "a", "om"));

        publish();

        assertThat(entries.packRows(language))
                .anyMatch(row -> row.entry().id().equals(x.id()) && row.state().landed());
        assertThat(rules.stored(language)).isEmpty();
    }

    @Test
    void a_fully_generated_pack_keeps_no_rule() {
        rules.add(language, SH);
        approved(saved(sound("a", SoundClass.VOWEL, "av")));
        approved(saved(spelling("a", "a", "a")));
        target.manifest = PackFile.render(new werger.domain.Language(language, "It"), entries.list(language), List.of())
                .orElseThrow();

        publish();

        assertThat(rules.stored(language)).isEmpty();
    }

    @Test
    void a_file_werger_did_not_write_leaves_the_list_alone() {
        rules.add(language, SH);
        approved(saved(sound("a", SoundClass.CONSONANT, "av")));
        target.words = Optional.of("written by a person\n");

        publish();

        assertThat(waiting()).containsExactly(SH);
    }

    private enum Stop {
        MANIFEST_UNREADABLE,
        WORD_FILE_UNREADABLE,
        HAND_WORDS_UNREADABLE,
        FOREIGN_MANIFEST,
        FOREIGN_WORD_FILE
    }

    private void arrange(Stop stop) {
        switch (stop) {
            case MANIFEST_UNREADABLE -> target.unreadable = Optional.of("language.toml");
            case WORD_FILE_UNREADABLE -> target.unreadable = Optional.of(WordFile.NAME);
            case HAND_WORDS_UNREADABLE -> target.unreadable = Optional.of(HandList.NAME);
            case FOREIGN_MANIFEST -> target.words = Optional.empty();
            case FOREIGN_WORD_FILE -> target.words = Optional.of("written by a person\n");
        }
    }

    private static Result<SourceError, PackPublication> outcomeOf(Stop stop) {
        return switch (stop) {
            case MANIFEST_UNREADABLE, WORD_FILE_UNREADABLE, HAND_WORDS_UNREADABLE -> Result.err(DOWN);
            case FOREIGN_MANIFEST -> Result.ok(new PackPublication.Foreign("drafts/x/language.toml"));
            case FOREIGN_WORD_FILE -> Result.ok(new PackPublication.Foreign("drafts/x/" + WordFile.NAME));
        };
    }

    /** One confirmed and one waiting rule that no entry needs, so a run that reaches the list changes it. */
    private List<String> seedHandList() {
        rules.add(language, SH);
        confirmAll();
        rules.add(language, X_IS_M);
        return storedRows();
    }

    private List<String> storedRows() {
        return fixture.jdbc()
                .queryForList(
                        "select r::text from pack_hand_rules r where language_code = ? order by id",
                        String.class,
                        language);
    }

    @ParameterizedTest
    @EnumSource
    void a_run_that_stops_early_leaves_the_list_alone(Stop stop) {
        List<String> before = seedHandList();
        arrange(stop);

        assertThat(publisher.publish(language)).isEqualTo(outcomeOf(stop));

        assertThat(storedRows()).isEqualTo(before);
    }

    @Test
    void a_run_that_does_not_stop_early_changes_the_list() {
        List<String> before = seedHandList();

        publish();

        assertThat(storedRows()).isNotEqualTo(before);
    }

    @Test
    void a_run_that_finds_another_at_work_leaves_the_list_alone() {
        List<String> before = seedHandList();
        var other = new AdvisoryPackLock(fixture.pool(), Duration.ofSeconds(1));
        var impatient = publisherWith(rules, Duration.ofMillis(200));

        var result = other.holding(language, _ -> impatient.publish(language));

        assertThat(result).contains(Result.ok(new PackPublication.Busy()));
        assertThat(storedRows()).isEqualTo(before);
    }

    private PackPublisher publisherWith(HandRuleRepo repo, Duration wait) {
        return new PackPublisher(
                entries, repo, target, fixture.transactions(), new AdvisoryPackLock(fixture.pool(), wait));
    }

    /** Fails after the run has changed the list, and before it commits. */
    private HandRuleRepo failingAfterTheUpdate(List<String> before) {
        return new HandRuleRepo(fixture.jdbc()) {
            @Override
            public Set<HandRule> waiting(String code) {
                assertThat(storedRows()).isNotEqualTo(before);
                throw new IllegalStateException("broken");
            }
        };
    }

    @Test
    void a_run_that_fails_while_it_updates_the_list_leaves_it_alone() {
        List<String> before = seedHandList();
        var broken = publisherWith(failingAfterTheUpdate(before), Duration.ofSeconds(10));

        assertThatThrownBy(() -> broken.publish(language)).hasMessage("broken");

        assertThat(storedRows()).isEqualTo(before);
    }

    private <T> T onAnotherThread(Supplier<T> work) throws InterruptedException, ExecutionException, TimeoutException {
        // Closing an executor would wait without a limit for work that the caller's open transaction blocks.
        return CompletableFuture.supplyAsync(work, Thread::startVirtualThread).get(10, TimeUnit.SECONDS);
    }

    @Test
    void a_confirmation_that_commits_while_a_run_is_open_stays() throws Exception {
        approved(saved(filed()));
        publishUpToDate();
        UUID id = idOf(X_IS_M);
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        User maintainer = maintainer();

        fixture.transactions().executeWithoutResult(status -> {
            publishUpToDate();
            try {
                assertThat(onAnotherThread(() -> handRules.confirm(maintainer, id)))
                        .isEqualTo(Result.ok(null));
            } catch (InterruptedException | ExecutionException | TimeoutException e) {
                throw new AssertionError(e);
            }
        });

        assertThat(confirmed()).containsExactly(X_IS_M);
        assertThat(waiting()).containsExactly(SH);
    }

    @Test
    void a_run_beside_an_open_confirmation_keeps_it_and_lists_the_new_rule() throws Exception {
        approved(saved(filed()));
        publishUpToDate();
        UUID id = idOf(X_IS_M);
        approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        confirmWhileARunWaits(id);

        assertThat(confirmed()).containsExactly(X_IS_M);
        assertThat(waiting()).containsExactly(SH);
    }

    /** Confirms the rule {@code id} and commits only once a run has reached that row and waits for it. */
    private void confirmWhileARunWaits(UUID id) throws InterruptedException, ExecutionException, TimeoutException {
        User maintainer = maintainer();
        AtomicReference<Future<?>> run = new AtomicReference<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.transactions().executeWithoutResult(status -> {
                assertThat(handRules.confirm(maintainer, id)).isEqualTo(Result.ok(null));
                run.set(executor.submit(this::publish));
                fixture.awaitBlockedByThisTransaction(run.get());
            });
            run.get().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void a_run_that_drops_an_unconfirmed_rule_keeps_it_when_its_confirmation_commits_first() throws Exception {
        PackEntry old = approved(saved(sound("ʃ", SoundClass.CONSONANT, "shev")));
        publish();
        UUID id = idOf(SH);
        replaced(old, sound("ʃ", SoundClass.CONSONANT, "shin"));

        confirmWhileARunWaits(id);

        assertThat(confirmed()).containsExactly(SH);
    }

    @Test
    void the_first_confirmation_stays() {
        rules.add(language, SH);
        UUID id = idOf(SH);
        User first = maintainer();
        assertThat(handRules.confirm(first, id)).isEqualTo(Result.ok(null));
        String stored = "select confirmed_by::text || ' ' || confirmed_at::text from pack_hand_rules where id = ?";
        String before = fixture.jdbc().queryForObject(stored, String.class, id);

        assertThat(handRules.confirm(maintainer(), id)).isEqualTo(Result.ok(null));

        assertThat(fixture.jdbc().queryForObject(stored, String.class, id)).isEqualTo(before);
        assertThat(handRules.confirm(first, UUID.randomUUID())).isEqualTo(Result.err(new EntryError.NotFound()));
    }

    @Test
    void a_waiting_rule_comes_with_an_example_and_only_to_a_maintainer() {
        PackEntry x = approved(saved(filed()));
        publishUpToDate();

        var listed = handRules.waiting(maintainer()).fold(error -> List.<HandRuleService.WaitingRule>of(), all -> all);

        assertThat(listed)
                .filteredOn(rule -> rule.listed().language().equals(language))
                .singleElement()
                .satisfies(rule -> assertThat(rule.example()).map(PackEntry::id).contains(x.id()));
        assertThat(handRules.waiting(author)).isEqualTo(Result.err(new EntryError.NotMaintainer()));
    }
}
