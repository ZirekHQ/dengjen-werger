package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class PackEntryReviewIT {
    private static final int ROUNDS = 25;

    private ItFixture db;
    private PackEntryService service;
    private String language;
    private User submitter;
    private User second;
    private User third;
    private User maintainer;

    @BeforeEach
    void connect() {
        db = ItFixture.open("pack-entry-review-it");
        service = serviceOn(new PackEntryRepo(db.jdbc()));
        language = db.newLanguage();
        submitter = speaker();
        second = speaker();
        third = speaker();
        maintainer = user(Role.MAINTAINER);
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private PackEntryService serviceOn(PackEntryRepo repo) {
        return new PackEntryService(repo, db.transactions(), Clock.systemUTC());
    }

    private User user(Role role) {
        return new User(
                db.newUser(),
                "unused",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private User speaker() {
        User user = user(Role.CONTRIBUTOR);
        service.acceptTerms(user, "my own speech", new Credit.None());
        new PackEntryRepo(db.jdbc()).addSpeaker(language, user.id());
        return user;
    }

    private PackEntry spelling(String letters) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                letters,
                List.of("a"),
                "av",
                List.of("a", "v"));
    }

    private UUID saved(String letters) {
        return service.save(submitter, spelling(letters)).fold(error -> null, PackEntry::id);
    }

    private UUID changed(UUID old, String letters) {
        return service.replace(submitter, old, spelling(letters)).fold(error -> null, PackEntry::id);
    }

    private UUID marked(String letters, String status) {
        UUID id = saved(letters);
        db.jdbc()
                .update(
                        "update pack_entries set status = ?::pack_entry_status, one_speaker = true where id = ?",
                        status,
                        id);
        return id;
    }

    private Result<EntryError, PackEntryStatus> review(PackEntryService on, User by, UUID id, ReviewVerdict verdict) {
        return on.review(by, id, verdict, Optional.of("checked"));
    }

    private Result<EntryError, PackEntryStatus> approve(User by, UUID id) {
        return review(service, by, id, ReviewVerdict.APPROVED);
    }

    private Result<EntryError, PackEntryStatus> reject(User by, UUID id) {
        return review(service, by, id, ReviewVerdict.REJECTED);
    }

    private String row(UUID id) {
        return db.jdbc()
                .queryForObject(
                        "select status::text || ' ' || one_speaker || ' ' || review_round from pack_entries where id = ?",
                        String.class,
                        id);
    }

    private int reviews(UUID id) {
        return db.jdbc()
                .queryForObject("select count(*) from pack_entry_reviews where entry_id = ?", Integer.class, id);
    }

    @Test
    void a_reopened_entry_is_reviewed_again_only_by_another_speaker() {
        UUID id = marked("a", "landed");

        assertThat(reject(second, id)).isEqualTo(Result.ok(PackEntryStatus.PENDING_REVIEW));
        assertThat(row(id)).isEqualTo("pending_review false 2");
        assertThat(approve(second, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(service.nextForReview(second, language)).isEmpty();
        assertThat(approve(third, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertThat(reviews(id)).isEqualTo(2);
    }

    @Test
    void the_same_reviewer_twice_is_a_conflict() {
        UUID id = saved("a");
        approve(second, id);
        db.jdbc().update("update pack_entries set status = 'pending_review' where id = ?", id);

        assertThat(approve(second, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(reviews(id)).isEqualTo(1);
    }

    @Test
    void the_next_entry_is_the_oldest_waiting_one_of_another_speaker() {
        UUID own = service.save(second, spelling("own")).fold(error -> null, PackEntry::id);
        UUID oldest = saved("a");
        UUID newer = saved("b");

        assertThat(service.nextForReview(second, language))
                .map(view -> view.entry().id())
                .contains(oldest);
        approve(second, oldest);
        assertThat(service.nextForReview(second, language))
                .map(view -> view.entry().id())
                .contains(newer);
        assertThat(service.nextForReview(submitter, language))
                .map(view -> view.entry().id())
                .contains(own);
        assertThat(service.nextForReview(user(Role.MAINTAINER), language)).isEmpty();
    }

    @Test
    void rejecting_a_change_of_a_landed_entry_lands_the_old_one_again() {
        UUID landed = marked("a", "landed");
        UUID change = changed(landed, "b");

        assertThat(reject(second, change)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(landed)).isEqualTo("landed true 1");
        assertThat(row(change)).isEqualTo("rejected false 1");
    }

    @Test
    void a_rejection_is_undone_while_another_entry_holds_the_landed_letters() {
        UUID landed = marked("a", "landed");
        UUID change = changed(landed, "b");
        UUID holder = saved("a");

        assertThat(reject(second, change)).isEqualTo(Result.err(new EntryError.KeyTaken(holder)));
        assertThat(row(change)).isEqualTo("pending_review false 1");
        assertThat(row(landed)).startsWith("superseded");
        assertThat(reviews(change)).isZero();
    }

    @Test
    void of_two_verdicts_at_once_exactly_one_counts() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID id = marked("a" + i, "one_speaker");

            var approval = CompletableFuture.supplyAsync(() -> approve(second, id));
            var rejection = CompletableFuture.supplyAsync(() -> reject(third, id));
            List<Result<EntryError, PackEntryStatus>> results = List.of(approval.join(), rejection.join());

            assertThat(results).filteredOn(r -> r instanceof Result.Ok<?, ?>).hasSize(1);
            assertThat(results).contains(Result.err(new EntryError.Conflict()));
            assertThat(row(id)).isIn("approved false 1", "pending_review false 2");
            assertThat(reviews(id)).isEqualTo(1);
        });
    }

    @Test
    void a_verdict_on_the_round_before_a_reopening_is_a_conflict() {
        UUID id = marked("a", "one_speaker");
        // The late reviewer has read round 1 when the other verdict reopens the entry.
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID entry) {
                Optional<ReviewState> read = super.reviewState(entry);
                reject(third, entry);
                return read;
            }
        });

        assertThat(review(late, second, id, ReviewVerdict.APPROVED)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(id)).isEqualTo("pending_review false 2");
        assertThat(reviews(id)).isEqualTo(1);
    }

    @Test
    void a_withdrawal_during_a_review_waits_for_it() {
        UUID id = saved("a");
        CountDownLatch reviewed = new CountDownLatch(1);
        var slow = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public boolean addReview(
                    UUID entry, int round, UUID reviewer, ReviewVerdict verdict, Optional<String> comment) {
                boolean added = super.addReview(entry, round, reviewer, verdict, comment);
                reviewed.countDown();
                pause();
                return added;
            }
        });

        var approval = CompletableFuture.supplyAsync(() -> review(slow, second, id, ReviewVerdict.APPROVED));
        await(reviewed);
        var withdrawal = service.withdraw(submitter, id);

        assertThat(approval.join()).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertThat(withdrawal).isInstanceOf(Result.Ok.class);
        assertThat(row(id)).startsWith("superseded");
    }

    @Test
    void a_review_during_a_withdrawal_is_a_conflict() {
        UUID id = saved("a");
        CountDownLatch withdrawn = new CountDownLatch(1);
        var slow = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public boolean withdraw(UUID entry) {
                boolean done = super.withdraw(entry);
                withdrawn.countDown();
                pause();
                return done;
            }
        });

        var withdrawal = CompletableFuture.supplyAsync(() -> slow.withdraw(submitter, id));
        await(withdrawn);
        var approval = approve(second, id);

        assertThat(withdrawal.join()).isInstanceOf(Result.Ok.class);
        assertThat(approval).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(reviews(id)).isZero();
    }

    @Test
    void a_rejection_beside_a_change_or_a_withdrawal_never_fails() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID landed = marked("l" + i, "landed");
            UUID change = changed(landed, "c" + i);

            var rejection = CompletableFuture.supplyAsync(() -> reject(second, change));
            var other = CompletableFuture.supplyAsync(() -> i % 2 == 0
                    ? service.withdraw(submitter, change).fold(error -> false, done -> true)
                    : changed(change, "d" + i) != null);
            rejection.join();
            other.join();

            assertThat(service.list(language))
                    .filteredOn(view -> view.status() == PackEntryStatus.LANDED)
                    .extracting(EntryView::entry)
                    .extracting(PackEntry::id)
                    .containsAll(i % 2 == 0 ? List.of(landed) : List.of());
        });
    }

    @Test
    void an_override_beside_a_review_leaves_one_of_them() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID id = saved("o" + i);

            var approval = CompletableFuture.supplyAsync(() -> approve(second, id));
            var override = CompletableFuture.supplyAsync(() -> service.override(maintainer, id));
            approval.join();
            override.join();

            assertThat(row(id)).isIn("approved false 1", "one_speaker true 1");
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
