package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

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
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class SignInServiceIT {
    private static final int REQUESTS = 8;
    private static final Result<SignInError, User> REFUSED = Result.err(new SignInError.DeletedSubject());

    private ItFixture db;
    private UserRepo users;
    private SignInService service;
    private AccountDeletionService deletions;

    @BeforeEach
    void connect() {
        db = ItFixture.open("sign-in-it");
        users = new UserRepo(db.jdbc());
        service = new SignInService(users, db.transactions());
        deletions = new AccountDeletionService(
                users,
                new WorkItemRepo(db.jdbc()),
                db.transactions(),
                new PackEntryRepo(db.jdbc()),
                language -> {},
                subject -> true);
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private User admitted(String subject) {
        User user = service.signIn(subject).fold(SignInServiceIT::unexpected, found -> found);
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

        User user = admitted(subject);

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
        User first = admitted(subject);

        assertThat(admitted(subject)).isEqualTo(first);
        assertThat(accountsOf(subject)).isEqualTo(1);
    }

    @Test
    void aDeletedSubjectNeverGetsAnotherAccount() {
        String subject = db.newSubject();
        deletions.delete(admitted(subject));

        assertThat(service.signIn(subject)).isEqualTo(REFUSED);
        assertThat(accountsOf(subject)).isZero();
    }

    @Test
    void simultaneousFirstSignInsCreateOneUser() throws Exception {
        String subject = db.newSubject();

        List<Result<SignInError, User>> results = race(() -> service.signIn(subject), () -> {});

        assertThat(results).hasSize(REQUESTS).allMatch(Result.Ok.class::isInstance);
        assertThat(results.stream().distinct()).hasSize(1);
        assertThat(accountsOf(subject)).isEqualTo(1);
    }

    @RepeatedTest(20)
    void requestsThatRaceADeletionLeaveNoAccount() throws Exception {
        String subject = db.newSubject();
        User user = admitted(subject);

        List<Result<SignInError, User>> results = race(() -> service.signIn(subject), () -> deletions.delete(user));

        assertThat(results)
                .hasSize(REQUESTS)
                .allSatisfy(result -> assertThat(
                                result.<Optional<UUID>>fold(_ -> Optional.empty(), found -> Optional.of(found.id())))
                        .isIn(Optional.empty(), Optional.of(user.id())));
        assertThat(accountsOf(subject)).isZero();
        assertThat(statusOf(user.id())).isEqualTo("deleted");
    }

    private String statusOf(UUID user) {
        return db.jdbc().queryForObject("select status from users where id = ?", String.class, user);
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
            Future<Result<SignInError, User>> request = executor.submit(() -> slow.signIn(subject));
            await(paused.reached);
            UUID user = admitted(subject).id();
            db.transactions().executeWithoutResult(_ -> {
                users.purge(user);
                paused.resume.countDown();
                db.awaitBlockedByThisTransaction(request);
            });

            assertThat(request.get()).isEqualTo(REFUSED);
        }
        assertThat(accountsOf(subject)).isZero();
    }
}
