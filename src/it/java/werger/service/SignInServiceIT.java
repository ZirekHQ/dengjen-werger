package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.ItFixture;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class SignInServiceIT {
    private static final int REQUESTS = 8;
    private static final Result<SignInError, User> REFUSED = Result.err(new SignInError.SignedInBeforeDeletion());

    private ItFixture db;
    private UserRepo users;
    private SignInService service;
    private AccountDeletionService deletions;

    @BeforeEach
    void connect() {
        db = ItFixture.open("sign-in-it");
        users = new UserRepo(db.jdbc());
        service = new SignInService(users, db.transactions());
        deletions = new AccountDeletionService(users, new WorkItemRepo(db.jdbc()), db.transactions());
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private static Optional<Instant> beforeTheDeletion() {
        return Optional.of(Instant.now().minusSeconds(60));
    }

    private static Optional<Instant> afterTheDeletion() {
        return Optional.of(Instant.now().plusSeconds(60));
    }

    private User admitted(String subject, Optional<Instant> signedInAt) {
        User user = service.signIn(subject, signedInAt).fold(SignInServiceIT::unexpected, found -> found);
        db.remember(user.id());
        return user;
    }

    private static User unexpected(SignInError error) {
        throw new AssertionError("refused: " + error);
    }

    private int accountsOf(String subject) {
        return db.jdbc()
                .queryForObject("select count(*) from users where auth_provider_ref = ?", Integer.class, subject);
    }

    @Test
    void aFirstSignInCreatesAnActiveContributor() {
        String subject = db.newSubject();

        User user = admitted(subject, beforeTheDeletion());

        assertThat(user.authProviderRef()).isEqualTo(subject);
        assertThat(user.role()).isEqualTo(Role.CONTRIBUTOR);
        assertThat(user.status()).isEqualTo(UserStatus.ACTIVE);
        assertThat(user.timezone().getId()).isEqualTo("UTC");
        assertThat(user.commitment()).isEmpty();
        assertThat(user.email()).isEmpty();
        assertThat(user.emailOptIn()).isFalse();
    }

    @Test
    void aLaterSignInFindsTheSameUser() {
        String subject = db.newSubject();
        User first = admitted(subject, beforeTheDeletion());

        assertThat(admitted(subject, afterTheDeletion())).isEqualTo(first);
        assertThat(accountsOf(subject)).isEqualTo(1);
    }

    @Test
    void aTokenFromBeforeTheDeletionCreatesNoAccount() {
        String subject = db.newSubject();
        deletions.delete(admitted(subject, beforeTheDeletion()).id());

        assertThat(service.signIn(subject, beforeTheDeletion())).isEqualTo(REFUSED);
        assertThat(service.signIn(subject, Optional.empty())).isEqualTo(REFUSED);
        assertThat(accountsOf(subject)).isZero();
    }

    @Test
    void aSignInAfterTheDeletionCreatesANewAccountThatOldTokensDoNotReach() {
        String subject = db.newSubject();
        User deleted = admitted(subject, beforeTheDeletion());
        deletions.delete(deleted.id());

        User fresh = admitted(subject, afterTheDeletion());

        assertThat(fresh.id()).isNotEqualTo(deleted.id());
        assertThat(service.signIn(subject, beforeTheDeletion())).isEqualTo(REFUSED);
        assertThat(service.signIn(subject, afterTheDeletion())).isEqualTo(Result.ok(fresh));
    }

    @Test
    void simultaneousFirstSignInsCreateOneUser() throws Exception {
        String subject = db.newSubject();

        List<Result<SignInError, User>> results = race(() -> service.signIn(subject, beforeTheDeletion()), () -> {});

        assertThat(results).hasSize(REQUESTS).allMatch(Result.Ok.class::isInstance);
        assertThat(results.stream().distinct()).hasSize(1);
        assertThat(accountsOf(subject)).isEqualTo(1);
    }

    @RepeatedTest(20)
    void requestsThatRaceADeletionLeaveNoAccount() throws Exception {
        String subject = db.newSubject();
        UUID user = admitted(subject, beforeTheDeletion()).id();

        race(() -> service.signIn(subject, beforeTheDeletion()), () -> deletions.delete(user));

        assertThat(accountsOf(subject)).isZero();
    }

    private List<Result<SignInError, User>> race(Callable<Result<SignInError, User>> request, Runnable rival)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result<SignInError, User>>> requests = IntStream.range(0, REQUESTS)
                    .mapToObj(_ -> executor.submit(() -> {
                        start.await();
                        return request.call();
                    }))
                    .toList();
            Future<?> other = executor.submit(() -> {
                start.await();
                rival.run();
                return null;
            });
            start.countDown();
            other.get();
            return requests.stream().map(SignInServiceIT::get).toList();
        }
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Stops between "no such user" and the insert, so a test can create and delete the account in that gap. */
    private static final class PausedBeforeInsert extends UserRepo {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        PausedBeforeInsert(JdbcTemplate jdbc) {
            super(jdbc);
        }

        @Override
        public void provision(String authProviderRef) {
            reached.countDown();
            await(resume);
            super.provision(authProviderRef);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void anInsertThatWaitsForTheDeletionToCommitCreatesNoAccount() throws Exception {
        String subject = db.newSubject();
        var paused = new PausedBeforeInsert(db.jdbc());
        var slow = new SignInService(paused, db.transactions());

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Result<SignInError, User>> request =
                    executor.submit(() -> slow.signIn(subject, beforeTheDeletion()));
            await(paused.reached);
            UUID user = admitted(subject, beforeTheDeletion()).id();
            db.transactions().executeWithoutResult(_ -> {
                users.purge(user);
                paused.resume.countDown();
                awaitBlockedByThisTransaction(request);
            });

            assertThat(request.get()).isEqualTo(REFUSED);
        }
        assertThat(accountsOf(subject)).isZero();
    }

    private void awaitBlockedByThisTransaction(Future<?> waiter) {
        Instant deadline = Instant.now().plusSeconds(10);
        String blocked = "select exists (select 1 from pg_locks "
                + "where not granted and pg_backend_pid() = any(pg_blocking_pids(pid)))";
        while (!db.jdbc().queryForObject(blocked, Boolean.class)) {
            if (waiter.isDone() || Instant.now().isAfter(deadline)) {
                throw new AssertionError("the insert never waited for the deletion");
            }
            Thread.onSpinWait();
        }
    }
}
