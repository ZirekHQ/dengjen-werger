package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PointsRepo;
import werger.adapters.db.ReviewRepo;
import werger.adapters.db.SubmissionRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Language;
import werger.domain.Review;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.Submission;
import werger.domain.TmSegment;
import werger.domain.WorkItem;
import werger.domain.WorkItemStatus;
import werger.ports.Result;
import werger.ports.SourceError;
import werger.ports.TranslationSource;

class ReviewServiceIT {
    private static final Instant NOW = Instant.parse("2026-09-01T12:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(10);

    private ItFixture db;
    private WorkItemRepo workItems;
    private ReviewService service;
    private final List<String> pushed = new ArrayList<>();
    private Result<SourceError, Void> pushResult = Result.ok(null);

    @BeforeEach
    void connect() {
        db = ItFixture.open("review-service-it");
        workItems = new WorkItemRepo(db.jdbc());
        service = new ReviewService(
                workItems,
                new SubmissionRepo(db.jdbc()),
                new ReviewRepo(db.jdbc()),
                new PointsRepo(db.jdbc()),
                new ApprovalService(new RecordingSource(), workItems, Clock.fixed(NOW, ZoneOffset.UTC)),
                new AccountGuard(new UserRepo(db.jdbc()), db.transactions()),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private final class RecordingSource implements TranslationSource {
        @Override
        public String adapterName() {
            return "review-service-it";
        }

        @Override
        public List<WorkItem> fetchWorkItems(Language language) {
            return List.of();
        }

        @Override
        public List<TmSegment> fetchMemory(Language language) {
            return List.of();
        }

        @Override
        public Result<SourceError, Void> submit(WorkItem item, String translation) {
            pushed.add(item.id().toString());
            return pushResult;
        }
    }

    private int reviewCount(Submission submission) {
        return db.jdbc()
                .queryForObject("select count(*) from reviews where submission_id = ?", Integer.class, submission.id());
    }

    @Test
    void anUntrustedApprovalHoldsTheItemForACountersign() {
        Submission submission = db.pendingSubmission(db.newUser(), NOW);

        var result =
                service.review(submission, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(result).isInstanceOf(Result.Ok.class);
        assertThat(db.statusOf(submission.workItem())).isEqualTo("awaiting_countersign");
        assertThat(reviewCount(submission)).isEqualTo(1);
    }

    @Test
    void rejectionMovesTheItemToRevisionPendingForTheSubmitter() {
        UUID submitter = db.newUser();
        Submission submission = db.pendingSubmission(submitter, NOW);

        service.review(
                submission, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.REJECTED, Optional.of("wrong register"));

        assertThat(workItems.find(submission.workItem()).orElseThrow().status())
                .isEqualTo(
                        new WorkItemStatus.RevisionPending(submitter, "wrong register", NOW.plusSeconds(48 * 3_600)));
    }

    @Test
    void rejectionWithoutACommentStillReachesRevisionPending() {
        Submission submission = db.pendingSubmission(db.newUser(), NOW);

        service.review(submission, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.REJECTED, Optional.empty());

        assertThat(db.statusOf(submission.workItem())).isEqualTo("revision_pending");
    }

    @Test
    void aSubmissionThatIsNotTheItemsCurrentOneCannotDecideIt() {
        Submission current = db.pendingSubmission(db.newUser(), NOW);
        Submission stale =
                new Submission(UUID.randomUUID(), current.workItem(), current.submitter(), "old", NOW.minusSeconds(60));
        new SubmissionRepo(db.jdbc()).insert(stale);

        var result = service.review(stale, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(result)
                .isInstanceOfSatisfying(
                        Result.Err.class,
                        err -> assertThat(err.error()).isInstanceOf(ReviewError.AlreadyDecided.class));
        assertThat(db.statusOf(current.workItem())).isEqualTo("pending_review");
        assertThat(reviewCount(stale)).isZero();
    }

    @Test
    void nextForReviewServesTheOldestSubmissionNotAChosenOne() {
        UUID submitter = db.newUser();
        db.pendingSubmission(submitter, NOW.plusSeconds(60));
        Submission oldest = db.pendingSubmission(submitter, NOW);

        assertThat(service.nextForReview(db.newUser()))
                .map(candidate -> candidate.submission().id())
                .contains(oldest.id());
    }

    @Test
    void simultaneousReviewsOfOneSubmissionHaveExactlyOneWinner() throws Exception {
        Submission submission = db.pendingSubmission(db.newUser(), NOW);
        List<UUID> reviewers = IntStream.range(0, 8).mapToObj(i -> db.newUser()).toList();
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> attempts = IntStream.range(0, reviewers.size())
                    .<Callable<Boolean>>mapToObj(i -> () -> {
                        start.await();
                        return service.review(
                                        submission, reviewers.get(i), Role.CONTRIBUTOR, verdictFor(i), Optional.empty())
                                instanceof Result.Ok<?, ?>;
                    })
                    .toList();
            List<Future<Boolean>> futures =
                    attempts.stream().map(executor::submit).toList();
            start.countDown();
            long winners = futures.stream().filter(ReviewServiceIT::get).count();

            assertThat(winners).isEqualTo(1);
            assertThat(reviewCount(submission)).isEqualTo(1);
            // Every reviewer here is an untrusted contributor, so a winning approval ends in awaiting_countersign.
            int expectedRows = db.statusOf(submission.workItem()).equals("awaiting_countersign") ? 2 : 1;
            assertThat(ledgerRows(submission)).isEqualTo(expectedRows);
        }
    }

    private int ledgerRows(Submission submission) {
        return db.jdbc()
                .queryForObject(
                        "select count(*) from points_ledger where submission_id = ?", Integer.class, submission.id());
    }

    @Test
    void approvalWritesBothPayoutsAndRejectionOnlyTheReviewers() {
        Submission approved = db.pendingSubmission(db.newUser(), NOW);
        Submission rejected = db.pendingSubmission(db.newUser(), NOW);

        service.review(approved, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty());
        service.review(rejected, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.REJECTED, Optional.empty());

        assertThat(ledgerRows(approved)).isEqualTo(2);
        assertThat(ledgerRows(rejected)).isEqualTo(1);
    }

    @Test
    void aReviewThatLosesTheRacePaysNobody() {
        Submission current = db.pendingSubmission(db.newUser(), NOW);
        Submission stale =
                new Submission(UUID.randomUUID(), current.workItem(), current.submitter(), "old", NOW.minusSeconds(60));
        new SubmissionRepo(db.jdbc()).insert(stale);

        service.review(stale, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(ledgerRows(stale)).isZero();
    }

    private static ReviewVerdict verdictFor(int index) {
        return index % 2 == 0 ? ReviewVerdict.APPROVED : ReviewVerdict.REJECTED;
    }

    private static boolean get(Future<Boolean> future) {
        try {
            return future.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aMaintainerApprovalPushesUpstreamAndMarksTheItemSynced() {
        Submission submission = db.pendingSubmission(db.newUser(), NOW);

        service.review(submission, db.newUser(), Role.MAINTAINER, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(pushed).containsExactly(submission.workItem().toString());
        assertThat(db.statusOf(submission.workItem())).isEqualTo("synced");
    }

    @Test
    void aReviewerWithoutAnEarnedRecordLeavesTheApprovalAwaitingACountersignAndUnpushed() {
        Submission submission = db.pendingSubmission(db.newUser(), NOW);

        service.review(submission, db.newUser(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(pushed).isEmpty();
        assertThat(db.statusOf(submission.workItem())).isEqualTo("awaiting_countersign");
    }

    // Nine approvals is the shortest perfect record that clears the trust bar; one rejection drops it below.
    private UUID contributorOneRejectionAwayFromLosingTrust() {
        UUID author = db.newUser();
        ReviewRepo reviewRepo = new ReviewRepo(db.jdbc());
        IntStream.range(0, 9).forEach(i -> {
            Submission earned = db.pendingSubmission(author, NOW);
            reviewRepo.insert(new Review(
                    earned.id(), db.newUser(), ReviewVerdict.APPROVED, Optional.empty(), NOW.minusSeconds(100 - i)));
        });
        return author;
    }

    @Test
    void aReviewWaitsForAConcurrentDecisionThatLowersTheReviewersTrust() throws Exception {
        UUID reviewer = contributorOneRejectionAwayFromLosingTrust();
        Submission lastOwn = db.pendingSubmission(reviewer, NOW);
        Submission toApprove = db.pendingSubmission(db.newUser(), NOW);
        ReviewRepo reviewRepo = new ReviewRepo(db.jdbc());
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                Future<?> rejection = executor.submit(() -> db.transactions().executeWithoutResult(status -> {
                    UUID rejecter = db.newUser();
                    reviewRepo.lockTrustOf(lastOwn.submitter(), rejecter);
                    reviewRepo.insert(
                            new Review(lastOwn.id(), rejecter, ReviewVerdict.REJECTED, Optional.empty(), NOW));
                    locked.countDown();
                    await(release);
                }));
                awaitSignalOrWorkerFailure(locked, rejection);
                Future<?> approval = executor.submit(() -> service.review(
                        toApprove, reviewer, Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty()));
                Awaitility.await().atMost(WAIT).until(this::aSessionWaitsOnAnAdvisoryLock);
                release.countDown();
                rejection.get(WAIT.toSeconds(), TimeUnit.SECONDS);
                approval.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }

        assertThat(pushed).isEmpty();
        assertThat(db.statusOf(toApprove.workItem())).isEqualTo("awaiting_countersign");
    }

    // A worker that fails before it signals would otherwise leave this waiting; surface its own failure instead.
    private static void awaitSignalOrWorkerFailure(CountDownLatch signal, Future<?> worker) throws Exception {
        Awaitility.await().atMost(WAIT).until(() -> signal.getCount() == 0 || worker.isDone());
        if (worker.isDone()) {
            worker.get();
        }
        assertThat(signal.getCount()).isZero();
    }

    private boolean aSessionWaitsOnAnAdvisoryLock() {
        Integer waiting = db.jdbc()
                .queryForObject(
                        "select count(*) from pg_locks where locktype = 'advisory' and not granted", Integer.class);
        return waiting != null && waiting > 0;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch was never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aFailedPushLeavesTheItemUpstreamApprovalPending() {
        pushResult = Result.err(new SourceError.Transient("503"));
        Submission submission = db.pendingSubmission(db.newUser(), NOW);

        service.review(submission, db.newUser(), Role.MAINTAINER, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(db.statusOf(submission.workItem())).isEqualTo("upstream_approval_pending");
    }

    @Test
    void aLostRaceNeverPushesUpstream() {
        Submission current = db.pendingSubmission(db.newUser(), NOW);
        Submission stale =
                new Submission(UUID.randomUUID(), current.workItem(), current.submitter(), "old", NOW.minusSeconds(60));
        new SubmissionRepo(db.jdbc()).insert(stale);

        service.review(stale, db.newUser(), Role.MAINTAINER, ReviewVerdict.APPROVED, Optional.empty());

        assertThat(pushed).isEmpty();
    }
}
