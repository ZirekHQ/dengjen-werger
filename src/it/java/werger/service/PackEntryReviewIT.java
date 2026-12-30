package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.Credit;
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
    // The common pool has one worker on two CPUs, so two tasks there would never run at the same time.
    private final ExecutorService racers = Executors.newVirtualThreadPerTaskExecutor();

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
        racers.close();
        if (db != null) {
            db.close();
        }
    }

    private <T> CompletableFuture<T> onItsOwnThread(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, racers);
    }

    private PackEntryService serviceOn(PackEntryRepo repo) {
        AccountGuard accounts = new AccountGuard(new UserRepo(db.jdbc()), db.transactions());
        return new PackEntryService(repo, accounts, Clock.systemUTC());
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
                        "update pack_entries set status = ?::pack_entry_status, one_speaker = true, overridden_by = ?, "
                                + "landed = ? where id = ?",
                        status,
                        maintainer.id(),
                        "landed".equals(status),
                        id);
        return id;
    }

    /** A landed entry that a second speaker reopened, so it waits in round 2. */
    private UUID reopenedLanded(String letters) {
        UUID id = marked(letters, "landed");
        reject(second, id);
        return id;
    }

    private Result<EntryError, Void> withdraw(UUID id) {
        return service.withdraw(submitter, id);
    }

    /** The maintainer, who is also a speaker of the language. */
    private User speakingMaintainer() {
        new PackEntryRepo(db.jdbc()).addSpeaker(language, maintainer.id());
        return maintainer;
    }

    @Test
    void a_maintainer_cannot_settle_their_own_override() {
        User both = speakingMaintainer();
        UUID id = saved("a");
        service.override(both, id);

        assertThat(approve(both, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(reject(both, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(id)).isEqualTo("one_speaker true 1");
        assertThat(reviews(id)).isZero();
    }

    @Test
    void the_maintainer_reviews_a_reopened_entry_like_any_speaker() {
        User both = speakingMaintainer();
        UUID id = saved("a");
        service.override(both, id);
        reject(second, id);

        assertThat(approve(both, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertThat(row(id)).isEqualTo("approved false 2");
    }

    @Test
    void a_verdict_read_before_the_same_maintainers_override_is_a_conflict() {
        User both = speakingMaintainer();
        UUID id = saved("a");
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID entry) {
                Optional<ReviewState> read = super.reviewState(entry);
                service.override(both, entry);
                return read;
            }
        });

        assertThat(review(late, both, id, ReviewVerdict.APPROVED)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(id)).isEqualTo("one_speaker true 1");
        assertThat(reviews(id)).isZero();
    }

    @Test
    void an_override_beside_a_verdict_of_the_same_maintainer_leaves_one_of_them() {
        User both = speakingMaintainer();
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID id = saved("s" + i);

            var approval = onItsOwnThread(() -> approve(both, id));
            var override = onItsOwnThread(() -> service.override(both, id));

            assertThat(List.of(approval.join(), override.join()))
                    .filteredOn(r -> r instanceof Result.Ok<?, ?>)
                    .hasSize(1);
            assertThat(row(id) + " " + reviews(id)).isIn("approved false 1 1", "one_speaker true 1 0");
        });
    }

    @Test
    void a_stale_override_never_moves_the_round_back() {
        UUID id = saved("a");
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID entry) {
                Optional<ReviewState> read = super.reviewState(entry);
                service.override(maintainer, entry);
                reject(third, entry);
                return read;
            }
        });

        assertThat(late.override(maintainer, id)).isEqualTo(Result.err(new EntryError.RejectedBySpeaker()));
        assertThat(row(id)).isEqualTo("pending_review false 2");
    }

    @Test
    void a_save_that_takes_the_key_after_the_holder_lookup_stops_the_rejection() {
        UUID landed = marked("a", "landed");
        UUID change = changed(landed, "b");
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<UUID> holderOfLandedKey(UUID standIn) {
                Optional<UUID> holder = super.holderOfLandedKey(standIn);
                CompletableFuture.supplyAsync(() -> saved("a")).join();
                return holder;
            }
        });

        assertThat(review(late, second, change, ReviewVerdict.REJECTED))
                .isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(change)).isEqualTo("pending_review false 1");
        assertThat(row(landed)).startsWith("superseded");
        assertThat(reviews(change)).isZero();
    }

    @Test
    void a_reopened_landed_entry_is_not_withdrawn() {
        UUID id = reopenedLanded("a");

        assertThat(withdraw(id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(id)).isEqualTo("pending_review false 2");
    }

    @Test
    void rejecting_a_change_of_a_reopened_landed_entry_gives_it_back_as_it_was() {
        UUID old = reopenedLanded("a");
        UUID change = changed(old, "b");

        assertThat(reject(third, change)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(old)).isEqualTo("pending_review false 2");
        assertThat(withdraw(old)).isEqualTo(Result.err(new EntryError.Conflict()));
    }

    @Test
    void withdrawing_a_change_of_a_reopened_landed_entry_gives_it_back_as_it_was() {
        UUID old = reopenedLanded("a");
        UUID change = changed(old, "b");

        assertThat(withdraw(change)).isInstanceOf(Result.Ok.class);
        assertThat(row(old)).isEqualTo("pending_review false 2");
    }

    @Test
    void approving_a_reopened_landed_entry_lands_it_again() {
        UUID id = reopenedLanded("a");

        assertThat(approve(third, id)).isEqualTo(Result.ok(PackEntryStatus.LANDED));
        assertThat(row(id)).isEqualTo("landed false 2");
    }

    @Test
    void a_maintainer_does_not_confirm_alone_a_reopened_landed_entry() {
        UUID id = reopenedLanded("a");

        assertThat(service.override(maintainer, id)).isEqualTo(Result.err(new EntryError.RejectedBySpeaker()));
        assertThat(row(id)).isEqualTo("pending_review false 2");
    }

    @Test
    void a_maintainer_does_not_confirm_alone_a_rejected_one_speaker_entry_but_a_second_speaker_does() {
        UUID id = marked("a", "one_speaker");
        reject(second, id);

        assertThat(service.override(maintainer, id)).isEqualTo(Result.err(new EntryError.RejectedBySpeaker()));
        assertThat(row(id)).isEqualTo("pending_review false 2");
        assertThat(approve(third, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
    }

    @Test
    void a_maintainer_confirms_alone_the_correction_of_a_rejected_entry() {
        UUID id = marked("a", "one_speaker");
        reject(second, id);
        service.acceptTerms(maintainer, "my own speech", new Credit.None());
        UUID corrected = service.replace(maintainer, id, spelling("b")).fold(error -> null, PackEntry::id);

        assertThat(service.override(maintainer, corrected)).isEqualTo(Result.ok(PackEntryStatus.ONE_SPEAKER));
    }

    @Test
    void a_rejection_that_commits_after_the_check_is_not_overridden() {
        UUID id = saved("a");
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public boolean lastVerdictRejects(UUID entry) {
                boolean rejected = super.lastVerdictRejects(entry);
                onItsOwnThread(() -> reject(second, entry)).join();
                return rejected;
            }
        });

        assertThat(late.override(maintainer, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(row(id)).isEqualTo("rejected false 1");
    }

    @Test
    void a_rejection_that_commits_after_the_maintainers_read_is_not_overridden() {
        UUID id = saved("a");
        var late = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID entry) {
                Optional<ReviewState> read = super.reviewState(entry);
                onItsOwnThread(() -> reject(second, entry)).join();
                return read;
            }
        });

        assertThat(late.override(maintainer, id)).isEqualTo(Result.err(new EntryError.RejectedBySpeaker()));
        assertThat(row(id)).isEqualTo("rejected false 1");
    }

    @Test
    void a_second_rejection_of_a_reopened_landed_entry_keeps_it_in_the_pack() {
        UUID id = reopenedLanded("a");

        assertThat(reject(third, id)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(id)).isEqualTo("rejected false 2");
        assertThat(withdraw(id)).isEqualTo(Result.err(new EntryError.Conflict()));
    }

    @Test
    void a_change_of_a_rejected_entry_in_the_pack_can_be_rejected_beside_a_newer_holder_of_its_letters() {
        UUID old = reopenedLanded("a");
        reject(third, old);
        UUID change = changed(old, "b");
        saved("a");

        assertThat(reject(second, change)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(old)).isEqualTo("rejected false 2");
    }

    @Test
    void rejecting_a_stand_in_that_has_landed_restores_nothing() {
        UUID old = marked("a", "landed");
        UUID change = changed(old, "b");
        landMarked(change);
        reject(second, change);

        assertThat(reject(third, change)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(old)).startsWith("superseded");
    }

    @Test
    void a_stand_in_that_has_landed_can_be_rejected_beside_a_newer_holder_of_the_old_letters() {
        UUID old = marked("a", "landed");
        UUID change = changed(old, "b");
        landMarked(change);
        reject(second, change);
        saved("a");

        assertThat(reject(third, change)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(row(old)).startsWith("superseded");
    }

    private void landMarked(UUID id) {
        db.jdbc()
                .update(
                        "update pack_entries set status = 'landed', one_speaker = true, overridden_by = ?, "
                                + "landed = true where id = ?",
                        maintainer.id(),
                        id);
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
        assertThat(approve(third, id)).isEqualTo(Result.ok(PackEntryStatus.LANDED));
        assertThat(reviews(id)).isEqualTo(2);
    }

    /** The submitter's word after the maintainer, who also speaks the language, edited it twice. */
    private UUID editedTwice(UUID old) {
        User editor = speakingMaintainer();
        service.acceptTerms(editor, "my own speech", new Credit.None());
        UUID first = service.replace(editor, old, spelling("b")).fold(error -> null, PackEntry::id);
        return service.replace(editor, first, spelling("c")).fold(error -> null, PackEntry::id);
    }

    private void assertNoAuthorReviews(UUID id) {
        for (User author : List.of(submitter, maintainer)) {
            assertThat(service.nextForReview(author, language)).isEmpty();
            assertThat(approve(author, id)).isEqualTo(Result.err(new EntryError.OwnEntry()));
            assertThat(reject(author, id)).isEqualTo(Result.err(new EntryError.OwnEntry()));
        }
        assertThat(reviews(id)).isZero();
    }

    @Test
    void no_author_reviews_an_entry_that_a_maintainer_edited() {
        UUID id = editedTwice(saved("a"));

        assertNoAuthorReviews(id);
        assertThat(approve(second, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
    }

    @Test
    void no_author_reviews_an_edit_of_a_landed_entry() {
        assertNoAuthorReviews(editedTwice(marked("a", "landed")));
    }

    @Test
    void no_author_settles_the_mark_of_a_maintainers_own_edit() {
        UUID id = editedTwice(saved("a"));
        service.override(maintainer, id);

        assertNoAuthorReviews(id);
        assertThat(row(id)).isEqualTo("one_speaker true 1");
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
        // A verdict read after a rejection is a verdict on the next round, so both must read before either writes.
        var bothRead = new CyclicBarrier(2);
        var together = serviceOn(new PackEntryRepo(db.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID entry) {
                Optional<ReviewState> read = super.reviewState(entry);
                await(bothRead);
                return read;
            }
        });
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID id = marked("a" + i, "one_speaker");

            var approval = onItsOwnThread(() -> review(together, second, id, ReviewVerdict.APPROVED));
            var rejection = onItsOwnThread(() -> review(together, third, id, ReviewVerdict.REJECTED));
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
                awaitABlockedSession();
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
                awaitABlockedSession();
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

    /** The listed entries that came from {@code ids}, each as its id, status and review count. */
    private List<String> live(UUID... ids) {
        List<UUID> round = List.of(ids);
        return service.list(language).stream()
                .filter(view -> round.contains(view.entry().id()))
                .map(view -> view.entry().id() + " " + view.status() + " "
                        + reviews(view.entry().id()))
                .toList();
    }

    @Test
    void a_rejection_beside_a_withdrawal_lands_the_old_entry_either_way() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID landed = marked("l" + i, "landed");
            UUID change = changed(landed, "c" + i);

            var rejection = onItsOwnThread(() -> reject(second, change));
            var withdrawal = onItsOwnThread(() -> withdraw(change));

            assertThat(withdrawal.join()).isInstanceOf(Result.Ok.class);
            boolean counted = rejection.join() instanceof Result.Ok<?, ?>;
            assertThat(live(landed, change)).containsExactly(landed + " LANDED 0");
            assertThat(row(change)).startsWith("superseded");
            assertThat(reviews(change)).isEqualTo(counted ? 1 : 0);
        });
    }

    @Test
    void a_rejection_beside_a_change_leaves_the_new_entry_waiting() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID landed = marked("l" + i, "landed");
            UUID change = changed(landed, "c" + i);

            var rejection = onItsOwnThread(() -> reject(second, change));
            var replacement = onItsOwnThread(() -> changed(change, "d" + i));
            UUID newer = replacement.join();
            boolean counted = rejection.join() instanceof Result.Ok<?, ?>;

            assertThat(newer).isNotNull();
            assertThat(row(change)).startsWith("superseded");
            assertThat(reviews(change)).isEqualTo(counted ? 1 : 0);
            assertThat(live(landed, change, newer))
                    .containsExactlyElementsOf(
                            counted
                                    ? List.of(landed + " LANDED 0", newer + " PENDING_REVIEW 0")
                                    : List.of(newer + " PENDING_REVIEW 0"));
            assertThat(standsFor(newer)).isEqualTo(counted ? Optional.empty() : Optional.of(landed));
        });
    }

    private Optional<UUID> standsFor(UUID id) {
        return Optional.ofNullable(
                db.jdbc().queryForObject("select replaces_landed from pack_entries where id = ?", UUID.class, id));
    }

    @Test
    void an_override_beside_a_review_leaves_one_of_them() {
        IntStream.range(0, ROUNDS).forEach(i -> {
            UUID id = saved("o" + i);

            var approval = onItsOwnThread(() -> approve(second, id));
            var override = onItsOwnThread(() -> service.override(maintainer, id));
            approval.join();
            override.join();

            assertThat(row(id) + " " + reviews(id)).isIn("approved false 1 1", "one_speaker true 1 0");
        });
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Returns once another session waits for a lock that this transaction holds. */
    private void awaitABlockedSession() {
        Instant deadline = Instant.now().plusSeconds(10);
        while (!blocksASession()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("no session waited for this transaction");
            }
            Thread.onSpinWait();
        }
    }

    private boolean blocksASession() {
        return Boolean.TRUE.equals(db.jdbc().queryForObject("""
                select exists (select 1 from pg_locks
                where not granted and pg_backend_pid() = any(pg_blocking_pids(pid)))
                """, Boolean.class));
    }
}
