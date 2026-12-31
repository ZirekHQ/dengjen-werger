package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static werger.service.EarlyStops.BROKEN;
import static werger.service.EarlyStops.DOWN;
import static werger.service.EarlyStops.attempt;
import static werger.service.EarlyStops.seededHandList;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.SoundClass;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/** Publishing into a pack with hand-written parts, through its word file. */
class WordPublisherTest {
    private static final URI PULL = URI.create("https://github.com/ZirekHQ/eDeng/pull/3");
    private static final String MANIFEST_PATH = "crates/edeng-zxx/pack/language.toml";
    private static final String WORDS_PATH = "crates/edeng-zxx/pack/volunteers.tsv";
    private static final String HEADER = "written\tsay\tnote\n";
    private static final String MANIFEST = WordSettlementTest.MANIFEST;

    private static final class StubEntries extends PackEntryRepo {
        final List<PackRow> rows = new ArrayList<>();
        final List<Contributor> contributors = new ArrayList<>();
        final List<UUID> settled = new ArrayList<>();
        Runnable beforeLock = () -> {};

        StubEntries() {
            super(new JdbcTemplate());
        }

        @Override
        public List<PackRow> packRows(String language) {
            return List.copyOf(rows);
        }

        @Override
        public List<Contributor> contributors(String language) {
            return contributors;
        }

        @Override
        public Set<UUID> authorsOf(List<UUID> ids) {
            return rows.stream()
                    .filter(row -> ids.contains(row.entry().id()))
                    .map(row -> row.entry().submitter())
                    .collect(Collectors.toSet());
        }

        @Override
        public Optional<String> baseVoice(String language) {
            return Optional.empty();
        }

        @Override
        public List<PackRow> lockRows(String language) {
            beforeLock.run();
            return List.copyOf(rows);
        }

        java.util.Map<UUID, UUID> leftOut = java.util.Map.of();

        @Override
        public java.util.Map<UUID, UUID> leftOut(String language) {
            return leftOut;
        }

        @Override
        public void storeLeftOut(String language, java.util.Map<UUID, UUID> inFavor) {
            leftOut = inFavor;
        }

        @Override
        public void store(PackRow row) {
            settled.add(row.entry().id());
            rows.replaceAll(old -> old.entry().id().equals(row.entry().id()) ? row : old);
        }
    }

    private static final class StubTarget implements PackTarget {
        Optional<String> words = Optional.of(HEADER);
        String manifest = MANIFEST;
        Optional<String> handWords = Optional.empty();
        Optional<SourceError> wordsFailure = Optional.empty();
        Optional<SourceError> manifestFailure = Optional.empty();
        Optional<SourceError> handWordsFailure = Optional.empty();
        Optional<SourceError> withdrawFailure = Optional.empty();
        final List<String> read = new ArrayList<>();
        final List<String> proposed = new ArrayList<>();
        final List<String> paths = new ArrayList<>();
        final List<String> descriptions = new ArrayList<>();
        final List<String> withdrawn = new ArrayList<>();

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            return manifestFailure
                    .<Result<SourceError, Snapshot>>map(Result::err)
                    .orElseGet(() -> Result.ok(new Snapshot(Optional.of(manifest), "main-sha", MANIFEST_PATH)));
        }

        @Override
        public Result<SourceError, Snapshot> beside(Snapshot base, String name) {
            read.add(name + "@" + base.revision());
            if (name.equals("words.tsv")) {
                return handWordsFailure
                        .<Result<SourceError, Snapshot>>map(Result::err)
                        .orElseGet(() ->
                                Result.ok(new Snapshot(handWords, base.revision(), "crates/edeng-zxx/pack/words.tsv")));
            }
            return wordsFailure
                    .<Result<SourceError, Snapshot>>map(Result::err)
                    .orElseGet(() -> Result.ok(new Snapshot(words, base.revision(), WORDS_PATH)));
        }

        @Override
        public Result<SourceError, URI> propose(
                String language, Snapshot base, String file, String description, BooleanSupplier held) {
            paths.add(base.path());
            proposed.add(file);
            descriptions.add(description);
            return Result.ok(PULL);
        }

        @Override
        public Result<SourceError, Void> withdraw(String language, BooleanSupplier held) {
            withdrawn.add(language);
            return withdrawFailure.<Result<SourceError, Void>>map(Result::err).orElseGet(() -> Result.ok(null));
        }

        void merge() {
            words = Optional.of(proposed.getLast());
        }
    }

    private final StubEntries entries = new StubEntries();
    private final StubTarget target = new StubTarget();
    private final PackPublisher publisher =
            new PackPublisher(entries, mock(HandRuleRepo.class), target, NoTransactions.template(), new StubLock());
    private int minute;

    private PackEntry.Spelling word(String letters, String written, String... sounds) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                "zxx",
                UUID.randomUUID(),
                Instant.EPOCH.plusSeconds(60L * minute++),
                Optional.empty(),
                letters,
                List.of(sounds),
                written,
                List.of(sounds));
    }

    private <E extends PackEntry> E row(E entry, PackEntryStatus status, boolean landed) {
        return row(entry, status, landed, Optional.empty());
    }

    private <E extends PackEntry> E row(E entry, PackEntryStatus status, boolean landed, Optional<UUID> replaces) {
        Optional<UUID> overrider =
                status == PackEntryStatus.ONE_SPEAKER ? Optional.of(UUID.randomUUID()) : Optional.empty();
        Optional<PackEntryStatus> from =
                status == PackEntryStatus.SUPERSEDED ? Optional.of(PackEntryStatus.LANDED) : Optional.empty();
        entries.rows.add(new PackRow(entry, new ReviewState(status, overrider, 1, landed), replaces, replaces, from));
        return entry;
    }

    private <E extends PackEntry> E approved(E entry) {
        return row(entry, PackEntryStatus.APPROVED, false);
    }

    private PackRow stored(PackEntry entry) {
        return entries.rows.stream()
                .filter(row -> row.entry().id().equals(entry.id()))
                .findFirst()
                .orElseThrow();
    }

    private void contributor(PackEntry entry, String sources, Credit credit) {
        entries.contributors.add(new Contributor(entry.submitter(), sources, credit));
    }

    private PackPublication publish() {
        return publisher
                .publish("zxx")
                .fold(
                        error -> {
                            throw new AssertionError(error);
                        },
                        outcome -> outcome);
    }

    private static final String LISTED = "Already in `words.tsv`, so left out of `volunteers.tsv`:";
    private static final String CONFLICT = "Conflicts with `words.tsv` (same word and condition, other sounds)";
    private static final String REMOVE = "Rules to remove from the hand-written rules, as no entry asks for them:";

    private static final String RULED = MANIFEST + """
            [[pass]]
            type = "letters"

            [[pass.rule]]
            match = "K"
            sounds = "k"
            """;

    private static String handList(String... rows) {
        return "written\tsay\tnote\twhen\n" + String.join("\n", rows) + "\n";
    }

    @Test
    void a_word_that_the_hand_written_list_has_is_left_out_and_named() {
        approved(word("k", "ka", "k", "a"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of(handList("ka\t/ka/\tnote\t"));

        var outcome = publish();

        assertThat(target.proposed).containsExactly(HEADER + "te\t/te/\t\n");
        assertThat(target.descriptions.getFirst())
                .contains(LISTED + "\nka /ka/")
                .doesNotContain(CONFLICT, "Left out of the pack:", REMOVE);
        assertThat(((PackPublication.Proposed) outcome).entries()).hasSize(1);
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_word_with_other_sounds_in_the_hand_written_list_is_named_as_a_conflict() {
        approved(word("k", "ka", "k", "a"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of("written\tsay\tnote\n\nka\t/ke/\t\n");

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "te\t/te/\t\n");
        assertThat(target.descriptions.getFirst())
                .contains(CONFLICT)
                .contains("ka /ka/, `words.tsv` has /ke/")
                .doesNotContain(LISTED, "Left out of the pack:");
    }

    @Test
    void a_hand_written_row_with_a_condition_does_not_leave_the_word_out() {
        approved(word("k", "ka", "k", "a"));
        target.handWords = Optional.of(handList("ka\t/ke/\t\tprev=te"));

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ka\t/ka/\t\n");
        assertThat(target.descriptions.getFirst()).doesNotContain(LISTED, CONFLICT);
    }

    @Test
    void a_word_the_loader_would_refuse_is_not_named_as_in_the_hand_written_list() {
        approved(word("k", "ka", "x"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of(handList("ka\t/x/\t\t"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("Left out of the pack:")
                .doesNotContain(LISTED, CONFLICT);
    }

    @Test
    void a_reading_in_another_unicode_form_is_the_same_reading() {
        target.manifest = MANIFEST.replace("\"a\"", "\"ã\"");
        approved(word("k", "ka", "k", "ã"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of(handList("ka\t/ka\u0303/\t\t"));

        publish();

        assertThat(target.descriptions.getFirst()).contains(LISTED).doesNotContain(CONFLICT);
    }

    @Test
    void nothing_is_proposed_when_the_hand_written_list_has_every_word() {
        approved(word("k", "ka", "k", "a"));
        target.handWords = Optional.of(handList("ka\t/ka/\t\t"));

        assertThat(publish()).isInstanceOf(PackPublication.UpToDate.class);
        assertThat(target.proposed).isEmpty();
    }

    private HandRuleRepo confirmed(ListedHandRule... listed) {
        HandRuleRepo repo = mock(HandRuleRepo.class);
        when(repo.stored("zxx")).thenReturn(List.of(listed));
        return repo;
    }

    private static ListedHandRule listed(HandRule rule) {
        return new ListedHandRule(UUID.randomUUID(), "zxx", rule);
    }

    private void publishWith(HandRuleRepo repo) {
        new PackPublisher(entries, repo, target, NoTransactions.template(), new StubLock()).publish("zxx");
    }

    @Test
    void a_confirmed_rule_that_eDeng_holds_without_a_live_entry_is_listed_for_removal() {
        target.manifest = RULED;
        approved(word("t", "te", "t", "e"));
        var letters = listed(new HandRule.Letters("k", List.of("k")));
        var sound = listed(new HandRule.Phoneme("a", SoundClass.VOWEL));
        var repo = confirmed(letters, sound);

        publishWith(repo);

        assertThat(target.descriptions.getFirst()).contains(REMOVE, "\nspelling k -> k", "\nvowel a");
        verify(repo, never()).remove(any());
    }

    @Test
    void the_text_follows_the_rules_while_the_proposed_file_stays_the_same() {
        target.manifest = RULED;
        approved(word("t", "te", "t", "e"));
        publish();

        publishWith(confirmed(listed(new HandRule.Phoneme("a", SoundClass.VOWEL))));

        assertThat(target.proposed.getLast()).isEqualTo(target.proposed.getFirst());
        assertThat(target.descriptions.getFirst()).doesNotContain(REMOVE);
        assertThat(target.descriptions.getLast()).contains(REMOVE);
    }

    @Test
    void an_unconfirmed_letter_rule_that_eDeng_holds_is_not_listed_for_removal() {
        target.manifest = RULED;
        approved(word("t", "te", "t", "e"));
        var letters = listed(new HandRule.Letters("k", List.of("k")));
        HandRuleRepo repo = confirmed(letters);
        when(repo.waiting("zxx")).thenReturn(Set.of(letters.rule()));

        publishWith(repo);

        verify(repo).removeUnconfirmed(letters.id());
        verify(repo, never()).markFound(any());
        assertThat(target.descriptions.getFirst()).doesNotContain(REMOVE);
    }

    @Test
    void a_rule_that_a_live_entry_needs_is_not_listed_for_removal() {
        target.manifest = RULED;
        row(word("k", "ko", "k"), PackEntryStatus.PENDING_REVIEW, false);
        approved(word("t", "te", "t", "e"));
        var letters = listed(new HandRule.Letters("k", List.of("k")));

        publishWith(confirmed(letters));

        assertThat(target.descriptions.getFirst()).doesNotContain(REMOVE);
    }

    private String textWith(PackEntry.Spelling live, HandRule confirmed) {
        row(live, PackEntryStatus.PENDING_REVIEW, false);
        approved(word("t", "te", "t", "e"));
        publishWith(confirmed(listed(confirmed)));
        return target.descriptions.getFirst();
    }

    @Test
    void a_sound_that_a_live_reading_or_letter_rule_uses_is_not_listed_for_removal() {
        var sound = new HandRule.Phoneme("a", SoundClass.VOWEL);
        var reading = PackEntries.spelling("k", List.of("k"), "ka", List.of("k", "ˈa"));
        var rule = PackEntries.spelling("a", List.of("a"), "te", List.of("t", "e"));

        assertThat(textWith(reading, sound)).doesNotContain(REMOVE);
        entries.rows.clear();
        target.descriptions.clear();
        assertThat(textWith(rule, sound)).doesNotContain(REMOVE);
    }

    @Test
    void a_sound_of_a_reading_with_two_groups_in_another_unicode_form_is_not_listed_for_removal() {
        target.manifest = MANIFEST.replace("\"a\"", "\"a\u0303\"");
        var live = PackEntries.spelling("k", List.of("k"), "ka", List.of("k", " ", "ã"));

        assertThat(textWith(live, new HandRule.Phoneme("ã", SoundClass.VOWEL))).doesNotContain(REMOVE);
    }

    @Test
    void a_sound_of_a_live_reading_that_waits_for_another_sound_is_not_listed_for_removal() {
        var live = PackEntries.spelling("k", List.of("k"), "kaj", List.of("k", "a", "ʒ"));

        assertThat(textWith(live, new HandRule.Phoneme("a", SoundClass.VOWEL))).doesNotContain(REMOVE);
        entries.rows.clear();
        target.descriptions.clear();
        target.manifest = MANIFEST.replace("\"e\"]", "\"e\", \"o\"]");
        assertThat(textWith(live, new HandRule.Phoneme("o", SoundClass.VOWEL))).contains(REMOVE, "\nvowel o");
    }

    @Test
    void a_sound_that_a_live_reading_has_only_inside_a_longer_one_is_listed_for_removal() {
        target.manifest = MANIFEST.replace("\"t\"]", "\"t\", \"s\", \"ts\"]");

        assertThat(textWith(word("c", "ce", "ts", "e"), new HandRule.Phoneme("s", SoundClass.CONSONANT)))
                .contains(REMOVE, "\nconsonant s");
    }

    @Test
    void a_sound_that_a_live_reading_uses_in_the_other_class_is_listed_for_removal() {
        target.manifest = MANIFEST.replace("\"e\"]", "\"e\", \"k\"]");

        assertThat(textWith(word("k", "ke", "k", "e"), new HandRule.Phoneme("k", SoundClass.VOWEL)))
                .contains(REMOVE, "\nvowel k");
    }

    @Test
    void a_letter_rule_that_a_live_entry_has_in_another_form_is_not_listed_for_removal() {
        target.manifest = RULED.replace("sounds = \"k\"", "sounds = \"kt\"");

        assertThat(textWith(word("k", "ko", "kt"), new HandRule.Letters("K", List.of("k", "t"))))
                .doesNotContain(REMOVE);
        entries.rows.clear();
        target.descriptions.clear();
        assertThat(textWith(word("K", "ko", "k", "t"), new HandRule.Letters("k", List.of("kt"))))
                .doesNotContain(REMOVE);
    }

    @Test
    void a_sound_that_a_live_reading_has_in_two_parts_is_not_listed_for_removal() {
        target.manifest = MANIFEST.replace("\"a\"", "\"\u00e3\"");
        var live = PackEntries.spelling("k", List.of("k"), "ka", List.of("k", "a", "\u0303"));

        assertThat(textWith(live, new HandRule.Phoneme("\u00e3", SoundClass.VOWEL)))
                .doesNotContain(REMOVE);
    }

    @Test
    void a_word_of_two_letter_rules_is_named_once_beside_the_hand_written_list() {
        approved(word("k", "ka", "k", "a"));
        approved(word("a", "ka", "k", "a"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of(handList("ka\t/ka/\t\t"));

        publish();

        assertThat(target.descriptions.getFirst()).containsOnlyOnce("\nka /ka/\n");
    }

    @Test
    void a_conflict_of_two_letter_rules_is_named_once() {
        approved(word("k", "ka", "k", "a"));
        approved(word("a", "ka", "k", "a"));
        approved(word("t", "te", "t", "e"));
        target.handWords = Optional.of(handList("ka\t/ke/\t\t"));

        publish();

        assertThat(target.descriptions.getFirst()).containsOnlyOnce("ka /ka/, `words.tsv` has /ke/");
    }

    @Test
    void a_reading_is_not_left_out_for_another_one_that_the_hand_written_list_replaces() {
        approved(word("k", "ka", "k", "a"));
        approved(word("t", "ka", "t", "a"));
        target.handWords = Optional.of(handList("ka\t/ka/\t\t"));

        publish();

        assertThat(entries.leftOut).isEmpty();
    }

    @Test
    void a_confirmed_rule_that_is_gone_from_eDeng_is_dropped_and_not_listed() {
        target.manifest = RULED;
        approved(word("t", "te", "t", "e"));
        var gone = listed(new HandRule.Phoneme("o", SoundClass.VOWEL));
        var repo = confirmed(gone);

        publishWith(repo);

        verify(repo).remove(gone.id());
        assertThat(target.descriptions.getFirst()).doesNotContain(REMOVE);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "type = \"letters\"\n[[pass.rule]]\nleft = [\"a\"]",
                "type = \"letters\"\n[[pass.rule]]\nright = [\"a\"]",
                "type = \"letters\"\n[[pass.rule]]\nscope = \"word\"",
                "type = \"stress\"\n[[pass.rule]]"
            })
    void a_rule_with_a_context_or_in_another_pass_is_not_the_confirmed_letter_rule(String pass) {
        target.manifest = MANIFEST + "\n[[pass]]\n" + pass + "\nmatch = \"m\"\nsounds = \"m\"\n";
        approved(word("t", "te", "t", "e"));
        var letters = listed(new HandRule.Letters("m", List.of("m")));
        var repo = confirmed(letters);

        publishWith(repo);

        verify(repo).remove(letters.id());
        assertThat(target.descriptions.getFirst()).doesNotContain(REMOVE);
    }

    @Test
    void approved_words_are_proposed_to_the_word_file_beside_the_manifest_sorted() {
        PackEntry ke = approved(word("k", "ke", "k", "e"));
        PackEntry ka = approved(word("k", "ka", "k", "ˈa"));

        assertThat(publish()).isInstanceOf(PackPublication.Proposed.class);

        assertThat(target.read).containsExactly("volunteers.tsv@main-sha", "words.tsv@main-sha");
        assertThat(target.paths).containsExactly(WORDS_PATH);
        assertThat(target.proposed).containsExactly(HEADER + "ka\t/kˈa/\t\nke\t/ke/\t\n");
        assertThat(entries.settled).isEmpty();
        assertThat(target.proposed.getFirst()).doesNotContain("[inventory]", "written by hand");
        assertThat(publish()).isEqualTo(new PackPublication.Proposed(PULL, List.of(ke.id(), ka.id())));
    }

    @Test
    void a_word_left_out_of_the_word_file_is_stored_until_the_cause_is_gone() {
        PackEntry first = approved(word("k", "ka", "k", "a"));
        PackEntry second = approved(word("t", "ka", "t", "a"));

        publish();

        assertThat(entries.leftOut).containsExactly(java.util.Map.entry(first.id(), second.id()));
        entries.rows.removeIf(row -> row.entry().id().equals(second.id()));
        publish();
        assertThat(entries.leftOut).isEmpty();
    }

    @Test
    void a_pack_that_nothing_can_be_published_beside_leaves_nothing_out() {
        approved(word("k", "ka", "k", "a"));
        entries.leftOut = java.util.Map.of(UUID.randomUUID(), UUID.randomUUID());
        target.words = Optional.empty();

        publish();

        assertThat(entries.leftOut).isEmpty();
    }

    @Test
    void an_approved_sound_that_a_maintainer_listed_by_hand_stops_waiting_for_a_hand_rule() {
        HandRuleRepo repo = mock(HandRuleRepo.class);
        Map<UUID, ListedHandRule> stored = new LinkedHashMap<>();
        Map<UUID, HandRule> waiting = new LinkedHashMap<>();
        doAnswer(call -> {
                    var listed = new ListedHandRule(UUID.randomUUID(), "zxx", call.getArgument(1));
                    stored.put(listed.id(), listed);
                    waiting.put(listed.id(), listed.rule());
                    return null;
                })
                .when(repo)
                .add(eq("zxx"), any());
        doAnswer(call -> waiting.remove(call.<UUID>getArgument(0))).when(repo).markFound(any());
        when(repo.stored("zxx")).thenAnswer(_ -> List.copyOf(stored.values()));
        when(repo.waiting("zxx")).thenAnswer(_ -> Set.copyOf(waiting.values()));
        var run = new PackPublisher(entries, repo, target, NoTransactions.template(), new StubLock());
        approved(PackEntries.vowel("o"));

        run.publish("zxx");
        assertThat(waiting.values()).containsExactly(new HandRule.Phoneme("o", SoundClass.VOWEL));
        target.manifest = MANIFEST.replace("\"e\"]", "\"e\", \"o\"]");
        run.publish("zxx");
        assertThat(waiting).isEmpty();
        run.publish("zxx");
        assertThat(waiting).isEmpty();
        verify(repo, never()).remove(any());
    }

    @Test
    void a_merged_word_lands_and_needs_no_proposal() {
        PackEntry ka = approved(word("k", "ka", "k", "a"));
        publish();
        target.merge();

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());

        assertThat(stored(ka).state().status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(target.withdrawn).containsExactly("zxx");
    }

    @Test
    void a_hand_written_pack_without_a_word_file_is_not_touched() {
        approved(word("k", "ka", "k", "a"));
        target.words = Optional.empty();

        assertThat(publish()).isEqualTo(new PackPublication.Foreign(MANIFEST_PATH));

        assertThat(target.proposed).isEmpty();
        assertThat(target.withdrawn).containsExactly("zxx");
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_manifest_that_does_not_name_its_sounds_is_not_published_beside() {
        approved(word("k", "ka", "k", "a"));
        target.manifest = "schema = 1\n";

        assertThat(publish()).isEqualTo(new PackPublication.Foreign(MANIFEST_PATH));
        assertThat(target.proposed).isEmpty();
    }

    @Test
    void a_word_file_werger_did_not_write_is_never_overwritten() {
        PackEntry.Spelling ka = approved(word("k", "ka", "k", "a"));
        approved(word("k", "ke", "k", "e"));
        String ours = HEADER + "ka\t/ka/\t\n";
        List<String> foreign = List.of(
                "",
                HEADER.strip(),
                HEADER + "ta\t/ta/\t\n",
                ours + "ta\t/ta/\t\n",
                ours + "# a comment\n",
                ours.replace("\t\n", "\ta note\n"),
                ours + "ka\t/ka/\t\n",
                HEADER + "ke\t/ke/\t\nka\t/ka/\t\n",
                ours.replace("\n", "\r\n"));

        for (String file : foreign) {
            target.words = Optional.of(file);
            assertThat(publish()).as(file).isEqualTo(new PackPublication.Foreign(WORDS_PATH));
        }
        assertThat(target.proposed).isEmpty();
        assertThat(entries.settled).isEmpty();
        assertThat(stored(ka).state().landed()).isFalse();
    }

    private enum Stop {
        LOCK_TAKEN,
        LOCK_FAILS,
        MANIFEST_UNREADABLE,
        WORD_FILE_UNREADABLE,
        HAND_WORDS_UNREADABLE,
        FOREIGN_MANIFEST,
        UNPARSED_MANIFEST,
        FOREIGN_WORD_FILE,
        FOREIGN_WITHDRAW_FAILS,
        SETTLEMENT_FAILS
    }

    private void arrange(Stop stop, StubLock lock) {
        switch (stop) {
            case LOCK_TAKEN -> lock.taken = true;
            case LOCK_FAILS -> lock.failure = Optional.of(BROKEN);
            case MANIFEST_UNREADABLE -> target.manifestFailure = Optional.of(DOWN);
            case WORD_FILE_UNREADABLE -> target.wordsFailure = Optional.of(DOWN);
            case HAND_WORDS_UNREADABLE -> target.handWordsFailure = Optional.of(DOWN);
            case FOREIGN_MANIFEST -> target.words = Optional.empty();
            case UNPARSED_MANIFEST -> target.manifest = "[";
            case FOREIGN_WORD_FILE -> target.words = Optional.of("written by a person\n");
            case FOREIGN_WITHDRAW_FAILS -> foreignAndNotWithdrawn();
            case SETTLEMENT_FAILS -> entries.beforeLock = EarlyStops::breakDown;
        }
    }

    private void foreignAndNotWithdrawn() {
        target.words = Optional.empty();
        target.withdrawFailure = Optional.of(DOWN);
    }

    private static Object outcomeOf(Stop stop) {
        return switch (stop) {
            case LOCK_TAKEN -> Result.ok(new PackPublication.Busy());
            case MANIFEST_UNREADABLE, WORD_FILE_UNREADABLE, HAND_WORDS_UNREADABLE, FOREIGN_WITHDRAW_FAILS ->
                Result.err(DOWN);
            case FOREIGN_MANIFEST, UNPARSED_MANIFEST -> Result.ok(new PackPublication.Foreign(MANIFEST_PATH));
            case FOREIGN_WORD_FILE -> Result.ok(new PackPublication.Foreign(WORDS_PATH));
            case LOCK_FAILS, SETTLEMENT_FAILS -> BROKEN;
        };
    }

    private PackPublisher publisherWith(StubHandRules rules, StubLock lock) {
        return new PackPublisher(entries, rules, target, NoTransactions.template(), lock);
    }

    @ParameterizedTest
    @EnumSource
    void a_run_that_stops_early_leaves_the_hand_list_alone(Stop stop) {
        StubHandRules rules = seededHandList();
        StubLock lock = new StubLock();
        List<ListedHandRule> before = rules.stored("zxx");
        arrange(stop, lock);

        assertThat(attempt(publisherWith(rules, lock))).isEqualTo(outcomeOf(stop));
        assertThat(rules.stored("zxx")).isEqualTo(before);
    }

    @Test
    void a_run_that_does_not_stop_early_drops_the_rule_no_entry_needs() {
        StubHandRules rules = seededHandList();

        attempt(publisherWith(rules, new StubLock()));

        assertThat(rules.stored("zxx")).isEmpty();
    }

    @Test
    void a_word_file_that_cannot_be_read_settles_nothing() {
        row(word("k", "ka", "k", "a"), PackEntryStatus.LANDED, true);
        target.wordsFailure = Optional.of(new SourceError.Transient("down"));

        assertThat(publisher.publish("zxx")).isEqualTo(Result.err(new SourceError.Transient("down")));
        assertThat(entries.settled).isEmpty();
        assertThat(target.withdrawn).isEmpty();
    }

    private void assertSecondRunIsQuiet() {
        publish();
        int stored = entries.settled.size();

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());

        assertThat(entries.settled).hasSize(stored);
        assertThat(target.proposed).isEmpty();
    }

    private void assertChangeTakesOver(PackEntry.Spelling old, PackEntry.Spelling change) {
        row(old, PackEntryStatus.SUPERSEDED, true);
        row(change, PackEntryStatus.APPROVED, false, Optional.of(old.id()));
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        assertSecondRunIsQuiet();

        assertThat(stored(change).state().landed()).isTrue();
        assertThat(stored(change).state().status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(stored(old).state().landed()).isFalse();
        assertThat(stored(old).state().status()).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    @Test
    void an_approved_change_of_the_letters_only_lands_and_nothing_flips() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");

        assertChangeTakesOver(old, spelling("kk", List.of("k", "a"), "ka", List.of("k", "a")));
    }

    @Test
    void an_approved_change_of_the_sounds_only_lands_and_nothing_flips() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");

        assertChangeTakesOver(old, spelling("k", List.of("t"), "ka", List.of("k", "a")));
    }

    @Test
    void a_rejected_landed_word_leaves_the_file_and_then_the_pack() {
        PackEntry ka = row(word("k", "ka", "k", "a"), PackEntryStatus.REJECTED, true);
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        assertThat(publish()).isEqualTo(new PackPublication.Proposed(PULL, List.of()));
        assertThat(target.proposed).containsExactly(HEADER);
        target.merge();
        publish();

        assertThat(stored(ka).state().landed()).isFalse();
        assertThat(stored(ka).state().status()).isEqualTo(PackEntryStatus.REJECTED);
    }

    @Test
    void a_landed_word_stays_until_its_change_is_confirmed() {
        PackEntry old = row(word("k", "ka", "k", "a"), PackEntryStatus.SUPERSEDED, true);
        row(word("k", "ke", "k", "e"), PackEntryStatus.PENDING_REVIEW, false, Optional.of(old.id()));
        approved(word("t", "ta", "t", "a"));
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ka\t/ka/\t\nta\t/ta/\t\n");
    }

    @Test
    void a_pack_that_became_hand_written_keeps_the_word_whose_change_waits() {
        PackEntry old = row(word("k", "ka", "k", "a"), PackEntryStatus.SUPERSEDED, true);
        row(word("kk", "kka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false, Optional.of(old.id()));

        publish();
        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ka\t/ka/\t\n", HEADER + "ka\t/ka/\t\n");
        assertThat(stored(old).state().landed()).isTrue();
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_confirmed_change_of_the_word_replaces_the_landed_one() {
        PackEntry old = row(word("k", "ka", "k", "a"), PackEntryStatus.SUPERSEDED, true);
        row(word("k", "ke", "k", "e"), PackEntryStatus.APPROVED, false, Optional.of(old.id()));
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ke\t/ke/\t\n");
    }

    @Test
    void of_two_readings_of_a_word_the_one_submitted_last_goes_in() {
        approved(word("k", "ka", "k", "a"));
        approved(word("t", "ka", "t", "a"));

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ka\t/ta/\t\n");
        assertThat(target.descriptions.getFirst()).contains("Left out of the pack:\nspelling k (ka)");
    }

    @Test
    void words_that_differ_only_in_what_the_pack_folds_away_are_one_word() {
        target.manifest = MANIFEST + "[fold]\nalphabet = \"akt\"\nmap = {}\n";
        approved(word("k", "ka", "k", "a"));
        approved(word("t", "ká", "t", "a"));
        approved(word("k", "Ka", "k", "e"));

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "Ka\t/ke/\t\nká\t/ta/\t\n");
    }

    @Test
    void entries_the_loader_would_refuse_are_left_out_and_listed() {
        approved(word("k", "ka", "k", "a"));
        approved(word("k", "two words", "k", "a"));
        approved(word("x", "ko", "o"));
        approved(word("t", "me@example.org", "t", "a"));

        publish();

        assertThat(target.proposed).containsExactly(HEADER + "ka\t/ka/\t\n");
        assertThat(target.descriptions.getFirst())
                .contains("spelling k (two words)", "spelling x (ko)", "spelling t ([email removed])")
                .doesNotContain("example.org");
    }

    @Test
    void only_the_authors_of_words_in_the_file_are_credited() {
        PackEntry written = approved(word("k", "ka", "k", "a"));
        PackEntry leftOut = approved(word("x", "ko", "o"));
        contributor(written, "a book", new Credit.Named("@written"));
        contributor(leftOut, "a song", new Credit.Named("@leftout"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("@written", "a book", "spelling x (ko)")
                .doesNotContain("@leftout", "a song");
    }

    @Test
    void the_body_says_how_a_missing_data_entry_gets_in() {
        approved(word("k", "ka", "k", "a"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("When `language.toml` has no `[[data]]` entry for `volunteers.tsv`, a maintainer adds it"
                        + " with `licence = \"CC0-1.0\"` in a pull request of its own and merges that first");
    }

    @Test
    void a_row_of_a_sound_the_manifest_no_longer_has_is_removed_and_listed() {
        row(word("k", "ko", "o"), PackEntryStatus.LANDED, true);
        target.words = Optional.of(HEADER + "ko\t/o/\t\n");

        publish();

        assertThat(target.proposed).containsExactly(HEADER);
        assertThat(target.descriptions.getFirst()).contains("Left out of the pack:\nspelling k (ko)");
    }

    @Test
    void the_body_names_the_licence_the_sources_the_rules_and_the_sounds() {
        PackEntry ka = approved(word("kk", "ka", "k", "a"));
        PackEntry e = row(vowel("e"), PackEntryStatus.ONE_SPEAKER, false);
        contributor(ka, "my grandmother", new Credit.Named("@octocat"));
        contributor(e, "a book", new Credit.None());

        publish();

        String body = target.descriptions.getFirst();
        assertThat(body)
                .contains(
                        "Licence: CC0-1.0",
                        "Credits:\n@octocat",
                        "One speaker only:\nsound e (example of e)",
                        "Letter rules to check against the hand-written rules:\nkk -> ka (ka /ka/)",
                        "Sounds to check against the hand-written rules:\nvowel e (example of e)",
                        "eDeng's check stops when a word is also in `words.tsv`");
        assertThat(body.indexOf("\n```\n")).isLessThan(body.indexOf("@octocat"));
        assertThat(body).endsWith("\nSources:\nmy grandmother\n```\n");
    }

    @Test
    void a_body_past_the_limit_is_cut_to_what_GitHub_accepts() {
        for (int i = 0; i < 1000; i++) {
            row(
                    word("t".repeat(100), "k".repeat(50) + "a".repeat(i % 10 + 1), "k"),
                    PackEntryStatus.ONE_SPEAKER,
                    false);
        }

        publish();

        assertThat(target.descriptions.getFirst()).hasSizeLessThan(65_536).contains("more lines left out");
    }

    @Test
    void the_last_word_gone_leaves_the_header_alone() {
        row(word("k", "ka", "k", "a"), PackEntryStatus.REJECTED, true);
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        publish();

        assertThat(target.proposed).containsExactly(HEADER);
    }

    @Test
    void a_sound_alone_or_a_new_source_opens_no_pull_request() {
        PackEntry ka = row(word("k", "ka", "k", "a"), PackEntryStatus.LANDED, true);
        PackEntry o = approved(vowel("o"));
        contributor(ka, "a source the file cannot name", new Credit.None());
        target.words = Optional.of(HEADER + "ka\t/ka/\t\n");

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());

        assertThat(target.proposed).isEmpty();
        assertThat(stored(o).state().landed()).isFalse();
    }
}
