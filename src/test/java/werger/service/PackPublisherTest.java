package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static werger.service.EarlyStops.BROKEN;
import static werger.service.EarlyStops.DOWN;
import static werger.service.EarlyStops.attempt;
import static werger.service.EarlyStops.seededHandList;
import static werger.service.PackEntries.consonant;
import static werger.service.PackEntries.sound;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.SoundClass;
import werger.ports.PackLock;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

class PackPublisherTest {
    private static final URI PULL = URI.create("https://github.com/ZirekHQ/eDeng/pull/3");
    private static final String CRATE = "crates/edeng-zxx/pack/language.toml";
    private static final String DRAFT = "drafts/zxx/language.toml";

    /** In memory; the SQL is proven against Postgres in the integration tests. */
    private static final class StubEntries extends PackEntryRepo {
        final List<PackRow> rows = new ArrayList<>();
        final List<Contributor> contributors = new ArrayList<>();
        final List<UUID> settled = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        Optional<String> baseVoice = Optional.empty();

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
            return baseVoice;
        }

        Runnable beforeLock = () -> {};

        java.util.Map<UUID, UUID> leftOut = java.util.Map.of();

        @Override
        public java.util.Map<UUID, UUID> leftOut(String language) {
            return leftOut;
        }

        @Override
        public void storeLeftOut(String language, java.util.Map<UUID, UUID> inFavor) {
            events.add("left out");
            leftOut = inFavor;
        }

        @Override
        public List<PackRow> lockRows(String language) {
            beforeLock.run();
            events.add("lock");
            return List.copyOf(rows);
        }

        @Override
        public void store(PackRow row) {
            settled.add(row.entry().id());
            events.add("store");
            rows.replaceAll(old -> old.entry().id().equals(row.entry().id()) ? row : old);
        }
    }

    private static final class StubTarget implements PackTarget {
        Optional<String> content = Optional.empty();
        String path = DRAFT;
        Optional<SourceError> failure = Optional.empty();
        final List<String> proposed = new ArrayList<>();
        final List<String> descriptions = new ArrayList<>();
        final List<String> withdrawn = new ArrayList<>();

        @Override
        public Result<SourceError, Void> withdraw(String language, BooleanSupplier held) {
            withdrawn.add(language);
            return failure.<Result<SourceError, Void>>map(Result::err).orElseGet(() -> Result.ok(null));
        }

        Optional<SourceError> readFailure = Optional.empty();

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            return readFailure
                    .<Result<SourceError, Snapshot>>map(Result::err)
                    .orElseGet(() -> Result.ok(new Snapshot(content, "main-sha", path)));
        }

        @Override
        public Result<SourceError, Snapshot> beside(Snapshot pack, String name) {
            return Result.ok(new Snapshot(Optional.empty(), pack.revision(), name));
        }

        @Override
        public Result<SourceError, URI> propose(
                String language, Snapshot base, String file, String description, BooleanSupplier held) {
            proposed.add(file);
            descriptions.add(description);
            return failure.<Result<SourceError, URI>>map(Result::err).orElseGet(() -> Result.ok(PULL));
        }
    }

    // A sound and spelling that keep a pack renderable. packOf always adds them, so its packs name "m".
    private static final PackEntry BASE_SOUND = PackEntries.consonant("m");
    private static final PackEntry BASE_SPELLING = spelling("m", "m");

    private final StubEntries entries = new StubEntries();
    private final StubTarget target = new StubTarget();
    private final StubLock lock = new StubLock();
    private final PackPublisher publisher =
            new PackPublisher(entries, mock(HandRuleRepo.class), target, NoTransactions.template(), lock);

    private PackEntry row(PackEntry entry, PackEntryStatus status, boolean landed) {
        return row(entry, status, landed, 1, Optional.empty());
    }

    private PackEntry row(PackEntry entry, PackEntryStatus status, boolean landed, int round, Optional<UUID> replaces) {
        Optional<UUID> overrider =
                status == PackEntryStatus.ONE_SPEAKER ? Optional.of(UUID.randomUUID()) : Optional.empty();
        Optional<PackEntryStatus> from =
                status == PackEntryStatus.SUPERSEDED ? Optional.of(PackEntryStatus.LANDED) : Optional.empty();
        entries.rows.add(
                new PackRow(entry, new ReviewState(status, overrider, round, landed), replaces, replaces, from));
        return entry;
    }

    /** Two landed entries, and a file that holds them unless the test has given one. */
    private void base() {
        row(BASE_SOUND, PackEntryStatus.LANDED, true);
        row(BASE_SPELLING, PackEntryStatus.LANDED, true);
        if (target.content.isEmpty()) {
            target.content = Optional.of(packOf());
        }
    }

    private PackEntry approved(PackEntry entry) {
        return row(entry, PackEntryStatus.APPROVED, false);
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

    /** What Werger itself would have written for these entries. */
    private static String packOf(PackEntry... holds) {
        StubEntries held = new StubEntries();
        StubTarget written = new StubTarget();
        for (PackEntry entry : Stream.concat(Stream.of(BASE_SOUND, BASE_SPELLING), Stream.of(holds))
                .toList()) {
            held.rows.add(new PackRow(
                    entry,
                    new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty()));
        }
        new PackPublisher(held, mock(HandRuleRepo.class), written, NoTransactions.template(), new StubLock())
                .publish("zxx");
        return written.proposed.getFirst();
    }

    @Test
    void nothing_is_proposed_without_a_spelling_and_the_open_pull_request_is_closed() {
        approved(vowel("a"));
        row(spelling("e", "e"), PackEntryStatus.PENDING_REVIEW, false);

        assertThat(publish()).isEqualTo(new PackPublication.NoSpelling());
        assertThat(target.proposed).isEmpty();
        assertThat(target.withdrawn).containsExactly("zxx");
    }

    @Test
    void an_up_to_date_pack_closes_the_open_pull_request() {
        target.content = Optional.of(packOf());
        base();

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());
        assertThat(target.withdrawn).containsExactly("zxx");
    }

    @Test
    void a_pull_request_that_cannot_be_closed_fails_the_run() {
        target.failure = Optional.of(new SourceError.Transient("down"));

        assertThat(publisher.publish("zxx")).isEqualTo(Result.err(new SourceError.Transient("down")));
    }

    @Test
    void settling_runs_in_one_transaction() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a));
        base();
        approved(a);

        new PackPublisher(entries, mock(HandRuleRepo.class), target, NoTransactions.recording(entries.events), lock)
                .publish("zxx");

        assertThat(entries.events).containsExactly("begin", "lock", "store", "commit");
    }

    @Test
    void a_spelling_left_out_of_the_manifest_is_stored_until_the_cause_is_gone() {
        base();
        PackEntry small = approved(spelling("q", "m"));
        PackEntry capital = approved(aMinuteLater(spelling("Q", "m")));

        publish();

        assertThat(entries.leftOut).containsExactly(java.util.Map.entry(small.id(), capital.id()));
        entries.events.clear();
        publish();
        assertThat(entries.events).doesNotContain("left out");

        entries.rows.removeIf(row -> row.entry().id().equals(capital.id()));
        publish();
        assertThat(entries.leftOut).isEmpty();
    }

    @Test
    void a_spelling_that_differs_from_the_kept_one_only_in_a_capital_letter_is_left_out() {
        base();
        PackEntry small = approved(spelling("q", List.of("m"), "qa", List.of("m")));
        PackEntry capital = approved(aMinuteLater(spelling("Q", List.of("m"), "qa", List.of("m"))));

        publish();

        assertThat(entries.leftOut).containsExactly(java.util.Map.entry(small.id(), capital.id()));
    }

    private static PackEntry aMinuteLater(PackEntry.Spelling entry) {
        return new PackEntry.Spelling(
                entry.id(),
                entry.language(),
                entry.submitter(),
                entry.submittedAt().plusSeconds(60),
                entry.note(),
                entry.letters(),
                entry.sounds(),
                entry.exampleWritten(),
                entry.exampleSaid());
    }

    /** The landed entries of {@link #base} stay in no file but the one the test gives. */
    private void baseWithoutFile() {
        base();
        target.content = Optional.empty();
    }

    @Test
    void an_absent_file_unlands_every_landed_entry_and_proposes_it_again() {
        baseWithoutFile();

        assertThat(publish())
                .isEqualTo(new PackPublication.Proposed(PULL, List.of(BASE_SOUND.id(), BASE_SPELLING.id())));

        assertThat(entries.rows).allSatisfy(row -> {
            assertThat(row.state().landed()).isFalse();
            assertThat(row.state().status()).isEqualTo(PackEntryStatus.APPROVED);
        });
    }

    @Test
    void an_entry_reviewed_during_the_check_says_it_was_not_checked() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a));
        base();
        approved(a);
        entries.beforeLock =
                () -> entries.rows.replaceAll(old -> old.entry().id().equals(a.id())
                        ? new PackRow(
                                a,
                                new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 2, false),
                                old.replaces(),
                                old.supersedes(),
                                old.supersededFrom())
                        : old);

        assertThat(publisher.recordLanded("zxx")).isFalse();
    }

    @Test
    void a_database_failure_during_the_check_says_it_was_not_checked() {
        for (RuntimeException failure : List.of(
                new DataAccessResourceFailureException("the publish lock failed"),
                new CannotCreateTransactionException("no connection"))) {
            PackPublisher broken = failingAtTheLock(failure);

            assertThat(broken.recordLanded("zxx")).isFalse();
            assertThatThrownBy(() -> broken.publish("zxx")).isSameAs(failure);
        }
    }

    private PackPublisher failingAtTheLock(RuntimeException failure) {
        PackLock failing = new PackLock() {
            @Override
            public <T> Optional<T> holding(String language, Function<BooleanSupplier, T> work) {
                throw failure;
            }
        };
        return new PackPublisher(entries, mock(HandRuleRepo.class), target, NoTransactions.template(), failing);
    }

    private enum Stop {
        LOCK_TAKEN,
        LOCK_FAILS,
        FILE_UNREADABLE,
        SETTLEMENT_FAILS
    }

    private void arrange(Stop stop) {
        switch (stop) {
            case LOCK_TAKEN -> lock.taken = true;
            case LOCK_FAILS -> lock.failure = Optional.of(BROKEN);
            case FILE_UNREADABLE -> target.readFailure = Optional.of(DOWN);
            case SETTLEMENT_FAILS -> entries.beforeLock = EarlyStops::breakDown;
        }
    }

    private static Object outcomeOf(Stop stop) {
        return switch (stop) {
            case LOCK_TAKEN -> Result.ok(new PackPublication.Busy());
            case FILE_UNREADABLE -> Result.err(DOWN);
            case LOCK_FAILS, SETTLEMENT_FAILS -> BROKEN;
        };
    }

    private PackPublisher publisherWith(StubHandRules rules) {
        return new PackPublisher(entries, rules, target, NoTransactions.template(), lock);
    }

    @ParameterizedTest
    @EnumSource
    void a_run_that_stops_early_leaves_the_hand_list_alone(Stop stop) {
        base();
        StubHandRules rules = seededHandList();
        List<ListedHandRule> before = rules.stored("zxx");
        arrange(stop);

        assertThat(attempt(publisherWith(rules))).isEqualTo(outcomeOf(stop));
        assertThat(rules.stored("zxx")).isEqualTo(before);
    }

    @Test
    void a_run_that_does_not_stop_early_clears_the_hand_list() {
        base();
        StubHandRules rules = seededHandList();

        attempt(publisherWith(rules));

        assertThat(rules.stored("zxx")).isEmpty();
    }

    @Test
    void a_failed_read_of_the_file_settles_nothing() {
        baseWithoutFile();
        target.readFailure = Optional.of(new SourceError.Transient("down"));

        assertThat(publisher.publish("zxx")).isEqualTo(Result.err(new SourceError.Transient("down")));
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_foreign_file_settles_nothing() {
        base();
        target.content = Optional.of("schema = 1\n");

        publish();

        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_body_past_the_limit_says_what_it_left_out_and_keeps_credits_and_sources() {
        base();
        for (int i = 0; i < 1000; i++) {
            row(spelling("q" + i, List.of("m"), "w".repeat(100), List.of("m")), PackEntryStatus.ONE_SPEAKER, false);
        }
        contributor(BASE_SOUND, "my grandmother", new Credit.Named("Rojda"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("Credits:\nRojda", "Sources:\nmy grandmother", "more lines left out")
                .contains("does not name all of them")
                .hasSizeLessThan(65_536);
    }

    @Test
    void one_speaker_entries_come_before_the_entries_left_out() {
        base();
        PackEntry removed = row(PackEntries.vowel("a"), PackEntryStatus.REJECTED, true);
        PackEntry lost = row(spelling("q", "a"), PackEntryStatus.LANDED, true);
        row(vowel("e"), PackEntryStatus.ONE_SPEAKER, false);
        target.content = Optional.of(packOf(removed, lost));

        publish();

        assertThat(target.descriptions.getFirst())
                .containsSubsequence("One speaker only:", "Left out of the pack:")
                .doesNotContain("does not name all of them");
    }

    @Test
    void a_hand_edited_source_line_is_merged_with_the_sources_of_the_contributors() {
        for (String edited : new String[] {"\"zeta; my \\\"own\\\" notes\"", "'zeta; my \"own\" notes'"}) {
            entries.rows.clear();
            entries.contributors.clear();
            base();
            PackEntry a = approved(vowel("a"));
            contributor(a, "a book; zeta", new Credit.None());
            target.content = Optional.of(packOf().replace("\"Knowledge of volunteers on Werger\"", edited));

            publish();

            String merged = "source = \"a book; my \\\"own\\\" notes; zeta\"";
            String proposed = target.proposed.getLast();
            assertThat(proposed).contains(merged);
            target.content = Optional.of(proposed);
            publish();
            assertThat(entries.settled).contains(a.id());
            approved(vowel("e"));
            publish();
            assertThat(target.proposed.getLast()).contains(merged);
        }
    }

    @Test
    void a_source_that_is_only_an_email_address_is_not_named_in_the_file() {
        base();
        PackEntry a = approved(vowel("a"));
        contributor(a, "me@example.org", new Credit.None());

        publish();

        assertThat(target.proposed.getFirst()).contains("source = \"Knowledge of volunteers on Werger\"");
    }

    @Test
    void an_email_address_in_an_example_word_is_masked_in_the_body() {
        base();
        row(sound(UUID.randomUUID(), "a", SoundClass.VOWEL, "me@example.org"), PackEntryStatus.ONE_SPEAKER, false);

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("sound a ([email removed])")
                .doesNotContain("example.org");
    }

    @Test
    void approved_and_one_speaker_entries_are_proposed() {
        base();
        PackEntry a = approved(vowel("a"));
        PackEntry b = row(spelling("a", "a"), PackEntryStatus.ONE_SPEAKER, false);
        row(vowel("e"), PackEntryStatus.PENDING_REVIEW, false);

        assertThat(publish()).isEqualTo(new PackPublication.Proposed(PULL, List.of(a.id(), b.id())));
        assertThat(target.proposed.getFirst()).contains("vowels = [\"a\"]", "match = \"a\"");
        assertThat(entries.settled).isEmpty();
        assertThat(target.withdrawn).isEmpty();
    }

    @Test
    void a_failed_proposal_settles_nothing() {
        base();
        approved(vowel("a"));
        target.failure = Optional.of(new SourceError.Transient("down"));

        assertThat(publisher.publish("zxx")).isEqualTo(Result.err(new SourceError.Transient("down")));
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void an_entry_the_default_branch_holds_is_settled_and_needs_no_proposal() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a));
        base();
        approved(a);

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());
        assertThat(entries.settled).containsExactly(a.id());
    }

    @Test
    void a_reopened_entry_that_reached_the_default_branch_is_settled() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a));
        base();
        row(a, PackEntryStatus.PENDING_REVIEW, false, 2, Optional.empty());

        publish();

        assertThat(entries.settled).containsExactly(a.id());
    }

    @Test
    void a_spelling_with_an_unknown_sound_is_neither_proposed_nor_settled() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a));
        base();
        row(a, PackEntryStatus.LANDED, true);
        approved(spelling("b", "b"));

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());
        assertThat(entries.settled).isEmpty();
    }

    @Test
    void a_landed_entry_stays_while_it_is_reopened_or_its_change_waits() {
        PackEntry reopened = vowel("e");
        PackEntry old = vowel("a");
        target.content = Optional.of(packOf(reopened, old));
        base();
        row(reopened, PackEntryStatus.PENDING_REVIEW, true, 2, Optional.empty());
        row(old, PackEntryStatus.SUPERSEDED, true);
        row(vowel("o"), PackEntryStatus.PENDING_REVIEW, false, 1, Optional.of(old.id()));
        approved(vowel("u"));

        publish();

        assertThat(target.proposed.getFirst()).contains("vowels = [\"a\", \"e\", \"u\"]");
    }

    @Test
    void a_confirmed_change_replaces_the_landed_entry() {
        PackEntry old = vowel("a");
        target.content = Optional.of(packOf(old));
        base();
        row(old, PackEntryStatus.SUPERSEDED, true);
        row(vowel("o"), PackEntryStatus.APPROVED, false, 1, Optional.of(old.id()));

        publish();

        assertThat(target.proposed.getFirst()).contains("vowels = [\"o\"]");
    }

    @Test
    void a_newer_entry_with_the_same_key_replaces_the_superseded_one() {
        PackEntry old = vowel("a");
        target.content = Optional.of(packOf(old));
        base();
        row(old, PackEntryStatus.SUPERSEDED, true);
        row(vowel("o"), PackEntryStatus.PENDING_REVIEW, false, 1, Optional.of(old.id()));
        approved(sound(UUID.randomUUID(), "a", SoundClass.CONSONANT, "word"));

        publish();

        assertThat(target.proposed.getFirst()).contains("vowels = []", "consonants = [\"a\", \"m\"]");
    }

    @Test
    void a_spelling_the_file_holds_that_loses_its_sound_is_named_in_the_description() {
        base();
        PackEntry removed = row(PackEntries.vowel("a"), PackEntryStatus.REJECTED, true);
        PackEntry lost = row(spelling("q", "a"), PackEntryStatus.LANDED, true);
        target.content = Optional.of(packOf(removed, lost));

        assertThat(publish()).isEqualTo(new PackPublication.Proposed(PULL, List.of()));

        assertThat(target.descriptions.getFirst()).contains("Left out of the pack:\nspelling q (");
    }

    @Test
    void a_removed_landed_entry_makes_a_proposal() {
        PackEntry a = vowel("a");
        PackEntry e = vowel("e");
        target.content = Optional.of(packOf(a, e));
        base();
        row(a, PackEntryStatus.LANDED, true);
        row(e, PackEntryStatus.REJECTED, true);

        assertThat(publish()).isEqualTo(new PackPublication.Proposed(PULL, List.of()));
        assertThat(target.proposed.getFirst()).contains("vowels = [\"a\"]");
    }

    @Test
    void a_hand_written_pack_is_never_overwritten() {
        String ours = packOf(vowel("a"));
        base();
        PackEntry a = approved(vowel("a"));
        approved(spelling("a", "a"));
        target.path = CRATE;
        List<String> foreign = List.of(
                ours.replace("vowels = [\"a\"]", "vowels = [\"a\", \"i\"]"),
                ours.replace("CC0-1.0", "MPL-2.0"),
                "# hand-written\n" + ours,
                ours.replace("map = {}", "map = { \"x\" = \"a\" }"),
                ours + "\n[[pass]]\ntype = \"stress\"\n",
                ours + "\n[[pass.rule]]\nmatch = \"i\"\nsounds = \"a\"\n",
                ours.replace("language = \"zxx\"", "language = \"kmr\""),
                "schema = 1\n");

        for (String content : foreign) {
            target.content = Optional.of(content);
            assertThat(publish()).isEqualTo(new PackPublication.Foreign(CRATE));
        }
        assertThat(target.proposed).isEmpty();
        assertThat(entries.settled).doesNotContain(a.id()).isEmpty();
    }

    @Test
    void a_pack_werger_cannot_replace_closes_wergers_open_pull_request() {
        target.content = Optional.of("schema = 1\n");

        assertThat(publish()).isEqualTo(new PackPublication.Foreign(DRAFT));
        assertThat(target.withdrawn).containsExactly("zxx");
    }

    @Test
    void a_pull_request_over_a_foreign_pack_that_cannot_be_closed_fails_the_run() {
        target.content = Optional.of("schema = 1\n");
        target.failure = Optional.of(new SourceError.Transient("down"));

        assertThat(publisher.publish("zxx")).isEqualTo(Result.err(new SourceError.Transient("down")));
    }

    @Test
    void a_run_that_cannot_get_the_lock_touches_nothing() {
        lock.taken = true;
        base();
        approved(vowel("a"));

        assertThat(publish()).isEqualTo(new PackPublication.Busy());
        assertThat(target.proposed).isEmpty();
        assertThat(target.withdrawn).isEmpty();
    }

    @Test
    void the_min_engine_of_an_existing_pack_is_kept() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a).replace("0.2.0-alpha.1", "0.9.0"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        approved(vowel("e"));

        publish();

        assertThat(target.proposed.getFirst()).contains("min_engine = \"0.9.0\"", "inventory_version = 2\n");
    }

    @Test
    void the_inventory_version_of_an_existing_pack_is_kept() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a).replace("inventory_version = 1", "inventory_version = 7"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        approved(spelling("e", "a"));

        publish();

        assertThat(target.proposed.getFirst()).contains("inventory_version = 7\n", "0.2.0-alpha.1");
    }

    @Test
    void changed_sounds_raise_the_inventory_version_once_over_the_file_on_main() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a).replace("inventory_version = 1", "inventory_version = 7"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        approved(vowel("e"));

        publish();
        approved(vowel("o"));
        publish();

        assertThat(target.proposed)
                .hasSize(2)
                .allSatisfy(file -> assertThat(file).contains("inventory_version = 8\n"));
    }

    @Test
    void a_new_consonant_alone_raises_the_inventory_version() {
        base();
        approved(consonant("n"));

        publish();

        assertThat(target.proposed.getFirst()).contains("inventory_version = 2\n");
    }

    @Test
    void a_source_the_file_does_not_name_is_proposed_without_an_entry_change() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a).replace("Knowledge of volunteers on Werger", "an older source"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        contributor(a, "a newer source", new Credit.None());

        publish();

        assertThat(target.proposed.getFirst()).contains("source = \"a newer source; an older source\"");
    }

    @Test
    void a_hand_formatted_source_line_that_names_every_source_makes_no_proposal() {
        PackEntry a = vowel("a");
        target.content =
                Optional.of(packOf(a).replace("\"Knowledge of volunteers on Werger\"", "'zeta; a newer source'"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        contributor(a, "a newer source", new Credit.None());

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());
    }

    @Test
    void the_fallback_text_as_a_contributed_source_is_not_proposed_again_after_the_merge() {
        PackEntry a = vowel("a");
        target.content = Optional.of(packOf(a).replace("Knowledge of volunteers on Werger", "an older source"));
        base();
        row(a, PackEntryStatus.LANDED, true);
        contributor(a, "Knowledge of volunteers on Werger; a newer source", new Credit.None());
        publish();
        target.content = Optional.of(target.proposed.getFirst());

        assertThat(publish()).isEqualTo(new PackPublication.UpToDate());
    }

    @Test
    void the_cut_note_counts_lines_not_entries() {
        base();
        PackEntry a = approved(vowel("a"));
        contributor(a, "x".repeat(70_000) + "\nsecond\nthird", new Credit.None());

        publish();

        assertThat(target.descriptions.getFirst()).contains("(3 more lines left out");
    }

    @Test
    void the_body_names_sources_licence_and_credits() {
        base();
        PackEntry a = approved(vowel("a"));
        PackEntry e = approved(vowel("e"));
        contributor(a, "my grandmother", new Credit.Named("Berfîn"));
        contributor(e, "a dictionary", new Credit.Alias("@octocat"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("my grandmother", "a dictionary", "CC0-1.0", "Berfîn", "@octocat")
                .doesNotContain(a.submitter().toString(), e.id().toString());
        assertThat(target.proposed.getFirst()).contains("source = \"a dictionary; my grandmother\"");
    }

    @Test
    void credit_none_puts_no_name_in_the_body() {
        base();
        PackEntry a = approved(vowel("a"));
        contributor(a, "kept after deletion", new Credit.None());

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("kept after deletion")
                .doesNotContain("Credits", a.submitter().toString());
    }

    @Test
    void one_speaker_entries_are_listed() {
        base();
        row(sound(UUID.randomUUID(), "a", SoundClass.VOWEL, "av"), PackEntryStatus.ONE_SPEAKER, false);
        row(spelling("a", "a"), PackEntryStatus.ONE_SPEAKER, false);
        approved(vowel("e"));

        publish();

        assertThat(target.descriptions.getFirst())
                .contains("One speaker only:\nsound a (av)\nspelling a (a)\n")
                .doesNotContain("sound e");
    }

    @Test
    void a_draft_names_the_borrowed_voice_and_a_crate_pack_does_not() {
        base();
        approved(vowel("a"));
        entries.baseVoice = Optional.of("tr_TR-fahrettin-medium");

        publish();
        target.path = CRATE;
        publish();

        assertThat(target.descriptions.getFirst())
                .contains("heard only in the borrowed voice `tr_TR-fahrettin-medium`");
        assertThat(target.descriptions.getLast()).doesNotContain("borrowed voice");
    }

    @Test
    void volunteer_text_cannot_leave_the_code_block_or_name_an_email_address() {
        base();
        PackEntry a = approved(vowel("a"));
        contributor(a, "````\n@octocat <me@example.org>", new Credit.Named("you@example.org"));

        publish();

        String body = target.descriptions.getFirst();
        assertThat(body).contains("\n`````\n", "@octocat").doesNotContain("@example.org");
        assertThat(body.indexOf("\n`````\n")).isLessThan(body.indexOf("@octocat"));
        assertThat(body).endsWith("\n`````\n");
        assertThat(target.proposed.getFirst()).doesNotContain("@example.org");
    }

    @Test
    void a_very_long_body_is_cut_to_what_GitHub_accepts() {
        base();
        PackEntry a = approved(vowel("a"));
        contributor(a, "x".repeat(100_000), new Credit.None());

        publish();

        assertThat(target.descriptions.getFirst().length()).isLessThan(65_536);
        assertThat(target.descriptions.getFirst()).endsWith("\n```\n");
    }

    @Test
    void a_code_that_is_not_three_lowercase_letters_never_reaches_the_target() {
        assertThat(publisher.publish("../x")).isInstanceOf(Result.Err.class);
        assertThat(target.proposed).isEmpty();
    }
}
