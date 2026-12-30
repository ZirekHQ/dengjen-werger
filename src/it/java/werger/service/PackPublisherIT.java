package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

class PackPublisherIT {
    private static final URI PULL = URI.create("https://github.com/ZirekHQ/eDeng/pull/3");
    private static final int ROUNDS = 25;

    private static final class StubTarget implements PackTarget {
        Optional<String> content = Optional.empty();
        final List<String> proposed = new ArrayList<>();

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            return Result.ok(new Snapshot(content, "main-sha", "drafts/" + language + "/language.toml"));
        }

        @Override
        public Result<SourceError, URI> propose(String language, Snapshot base, String file, String description) {
            proposed.add(file);
            return Result.ok(PULL);
        }

        @Override
        public Result<SourceError, Void> withdraw(String language) {
            return Result.ok(null);
        }

        void merge() {
            content = Optional.of(proposed.getLast());
        }
    }

    private final StubTarget target = new StubTarget();
    private ItFixture fixture;
    private PackEntryRepo entries;
    private PackPublisher publisher;
    private PackEntryService service;
    private UUID submitter;
    private String language;

    @BeforeEach
    void open() {
        fixture = ItFixture.open("packpublisher");
        entries = new PackEntryRepo(fixture.jdbc());
        publisher = new PackPublisher(entries, target, fixture.transactions());
        service = new PackEntryService(entries, fixture.transactions(), Clock.systemUTC());
        submitter = fixture.newUser();
        language = newCode();
        landedBase();
    }

    @AfterEach
    void close() {
        if (fixture != null) {
            fixture.close();
        }
    }

    private String newCode() {
        while (true) {
            String code = ThreadLocalRandom.current()
                    .ints(3, 'a', 'z' + 1)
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

    /** A pack needs a spelling, so every test starts with one that has landed. */
    private void landedBase() {
        PackEntry sound = stored(new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                "m",
                SoundClass.CONSONANT,
                "word"));
        PackEntry spelling = stored(new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                "m",
                List.of("m"),
                "om",
                List.of("m")));
        for (PackEntry entry : List.of(sound, spelling)) {
            move(entry, PackEntryStatus.APPROVED);
            assertThat(settle(row(entry))).isTrue();
        }
    }

    private PackEntry stored(PackEntry entry) {
        assertThat(entries.insertIfFree(entry)).isTrue();
        return entry;
    }

    private PackEntry draft(String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                symbol,
                SoundClass.VOWEL,
                "word");
    }

    private PackEntry vowel(String symbol) {
        return stored(draft(symbol));
    }

    private PackEntry approvedVowel(String symbol) {
        PackEntry entry = vowel(symbol);
        move(entry, PackEntryStatus.APPROVED);
        return entry;
    }

    private void move(PackEntry entry, PackEntryStatus to) {
        ReviewState from = state(entry);
        assertThat(entries.move(entry.id(), from, from.decided(to))).isTrue();
    }

    private ReviewState state(PackEntry entry) {
        return entries.reviewState(entry.id()).orElseThrow();
    }

    private PackRow row(PackEntry entry) {
        return entries.packRows(language).stream()
                .filter(row -> row.entry().id().equals(entry.id()))
                .findFirst()
                .orElseThrow();
    }

    private boolean settle(PackRow row) {
        return Boolean.TRUE.equals(fixture.transactions().execute(status -> entries.settle(row)));
    }

    private Result<SourceError, PackPublication> publish() {
        return publisher.publish(language);
    }

    private User account(UUID id, Role role) {
        return new User(
                id, "unused", role, UserStatus.ACTIVE, ZoneId.of("UTC"), Optional.empty(), Optional.empty(), false);
    }

    private User author() {
        User user = account(submitter, Role.CONTRIBUTOR);
        service.acceptTerms(user, "my own speech", new Credit.None());
        entries.addSpeaker(language, submitter);
        return user;
    }

    private PackEntry changed(User by, PackEntry old, String symbol) {
        return service.replace(by, old.id(), draft(symbol)).fold(error -> null, entry -> entry);
    }

    /** A confirmed entry whose pull request has merged before any run has seen it. */
    private PackEntry merged(String symbol) {
        PackEntry entry = vowel(symbol);
        User maintainer = account(fixture.newUser(), Role.MAINTAINER);
        assertThat(service.override(maintainer, entry.id())).isInstanceOf(Result.Ok.class);
        publish();
        target.merge();
        return entry;
    }

    private void assertLandedAgain(PackEntry entry) {
        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(entry).landed()).isTrue();
        assertThat(state(entry).oneSpeaker()).isTrue();
    }

    @Test
    void an_entry_lands_once_the_file_holds_it() {
        PackEntry a = approvedVowel("a");

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.Proposed(PULL, List.of(a.id()))));
        assertThat(state(a).landed()).isFalse();

        target.merge();

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(a).landed()).isTrue();
    }

    @Test
    void a_merged_entry_changed_before_a_run_stays_while_the_change_waits() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(state(a).landed()).isTrue();
        assertThat(row(b).replaces()).contains(a.id());
        assertThat(service.withdraw(author, b.id())).isInstanceOf(Result.Ok.class);
        assertLandedAgain(a);
    }

    @Test
    void a_change_withdrawn_before_any_run_gives_the_merged_entry_back() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry c = changed(author, changed(author, a, "e"), "i");
        assertThat(service.withdraw(author, c.id())).isInstanceOf(Result.Ok.class);

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertLandedAgain(a);
    }

    @Test
    void a_change_rejected_before_any_run_gives_the_merged_entry_back() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);
        assertThat(service.review(
                        account(reviewer, Role.CONTRIBUTOR), b.id(), ReviewVerdict.REJECTED, Optional.empty()))
                .isInstanceOf(Result.Ok.class);

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertLandedAgain(a);
    }

    @Test
    void a_merged_entry_that_another_holds_the_key_of_leaves_the_change_waiting() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");
        PackEntry other = vowel("a");
        assertThat(service.withdraw(author, b.id())).isInstanceOf(Result.Ok.class);

        publish();

        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(state(a).landed()).isTrue();
        assertThat(state(other).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void the_languages_with_a_confirmed_entry_still_to_land_are_listed() {
        assertThat(entries.languagesWaiting()).doesNotContain(language);

        approvedVowel("a");

        assertThat(entries.languagesWaiting()).contains(language);
    }

    @Test
    void a_row_that_changed_since_it_was_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        PackRow read = row(a);
        ReviewState from = state(a);
        assertThat(entries.move(a.id(), from, from.reopened())).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a)).isEqualTo(from.reopened());
    }

    @Test
    void a_row_marked_since_it_was_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        PackRow read = row(a);
        ReviewState from = state(a);
        var marked = new ReviewState(from.status(), Optional.of(submitter), from.round(), from.landed());
        assertThat(entries.move(a.id(), from, marked)).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a).landed()).isFalse();
    }

    @Test
    void a_row_in_a_later_round_than_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();
        PackRow read = row(a);
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a).landed()).isFalse();
    }

    @Test
    void a_reopened_row_lands_once_and_keeps_waiting() {
        PackEntry a = approvedVowel("a");
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();
        PackRow read = row(a);

        assertThat(settle(read)).isTrue();
        assertThat(settle(read)).isFalse();
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(a).landed()).isTrue();
    }

    @Test
    void settling_takes_no_entry_out_of_the_pack_that_is_still_live() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.standFor(standIn.id(), old.id());

        assertThat(settle(row(standIn))).isTrue();

        assertThat(state(old).landed()).isTrue();
    }

    @Test
    void settling_a_stand_in_takes_the_old_entry_out_of_the_pack() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        assertThat(entries.supersede(old.id())).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.standFor(standIn.id(), old.id());

        assertThat(settle(row(standIn))).isTrue();

        assertThat(row(standIn).replaces()).isEmpty();
        assertThat(state(standIn).landed()).isTrue();
        assertThat(state(old).landed()).isFalse();
    }

    @Test
    void a_rolled_back_settle_leaves_both_entries_as_they_were() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        assertThat(entries.supersede(old.id())).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.standFor(standIn.id(), old.id());

        fixture.transactions().executeWithoutResult(status -> {
            entries.settle(row(standIn));
            status.setRollbackOnly();
        });

        assertThat(state(standIn).landed()).isFalse();
        assertThat(state(old).landed()).isTrue();
    }

    @Test
    void settle_against_a_reopening_lets_exactly_one_through() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry entry = approvedVowel("a" + round);
            PackRow read = row(entry);
            ReviewState from = read.state();

            var won = race(() -> settle(read), () -> entries.move(entry.id(), from, from.reopened()));

            assertThat(won.first()).isNotEqualTo(won.second());
            assertThat(state(entry).landed()).isEqualTo(won.first());
        }
    }

    @Test
    void settle_against_a_change_of_the_stand_in_keeps_one_entry_in_the_pack() throws Exception {
        User author = author();
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry old = approvedVowel("a" + round);
            assertThat(settle(row(old))).isTrue();
            PackEntry standIn = changed(author, old, "e" + round);
            move(standIn, PackEntryStatus.APPROVED);
            PackRow read = row(standIn);
            int number = round;

            var won = race(() -> settle(read), () -> changed(author, standIn, "i" + number));

            PackEntry inPack = won.first() ? standIn : old;
            assertThat(row(won.second()).replaces()).contains(inPack.id());
            assertThat(state(inPack).landed()).isTrue();
            assertThat(state(won.first() ? old : standIn).landed()).isFalse();
        }
    }

    @Test
    void a_run_against_the_withdrawal_of_a_change_gives_the_merged_entry_back() throws Exception {
        User author = author();
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry a = merged("a" + round);
            PackEntry b = changed(author, a, "e" + round);

            var won = race(this::publish, () -> service.withdraw(author, b.id()));

            assertThat(won.second()).isInstanceOf(Result.Ok.class);
            assertLandedAgain(a);
        }
    }

    private record Outcome<A, B>(A first, B second) {}

    private <A, B> Outcome<A, B> race(Supplier<A> first, Supplier<B> second)
            throws InterruptedException, ExecutionException {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<A> a = executor.submit(() -> after(start, first));
            Future<B> b = executor.submit(() -> after(start, second));
            return new Outcome<>(a.get(), b.get());
        }
    }

    private static <T> T after(CyclicBarrier start, Supplier<T> work)
            throws InterruptedException, BrokenBarrierException, TimeoutException {
        start.await(10, TimeUnit.SECONDS);
        return work.get();
    }

    @Test
    void the_contributors_and_the_borrowed_voice_of_a_language_are_read() {
        entries.saveTerms(submitter, "a book", new Credit.Alias("alias"));
        fixture.newUser();
        vowel("a");

        assertThat(entries.contributors(language))
                .containsExactly(new Contributor(submitter, "a book", new Credit.Alias("alias")));
        assertThat(entries.baseVoice(language)).contains("a-voice");
    }
}
