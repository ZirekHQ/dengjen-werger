package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.EntryError;
import werger.service.PackEntryService;

class UserRepoIT {
    private static final String ADAPTER = "user-repo-it";

    private ItFixture db;
    private UserRepo repo;

    /** Opens the database, or skips the test when no credentials are set. */
    @BeforeEach
    void connect() {
        db = ItFixture.open(ADAPTER);
        repo = new UserRepo(db.jdbc());
    }

    /** Removes the users this test created. */
    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    /**
     * A subject the fixture's clean-up will remove.
     *
     * @return a new subject owned by this test
     */
    private static String newSubject() {
        return ADAPTER + "-" + UUID.randomUUID();
    }

    /**
     * How many users have this subject.
     *
     * @param subject the provider subject
     * @return the number of rows
     */
    private int countOf(String subject) {
        return db.jdbc()
                .queryForObject("select count(*) from users where auth_provider_ref = ?", Integer.class, subject);
    }

    @Test
    void aFirstSignInCreatesAnActiveContributor() {
        String subject = newSubject();

        User user = repo.findOrProvision(subject);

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
        String subject = newSubject();
        User first = repo.findOrProvision(subject);

        assertThat(repo.findOrProvision(subject)).isEqualTo(first);
        assertThat(countOf(subject)).isEqualTo(1);
    }

    @Test
    void anUnknownSubjectIsNotFound() {
        assertThat(repo.findByAuthProviderRef(newSubject())).isEmpty();
    }

    @Test
    void aStoredCommitmentIsRead() {
        String subject = newSubject();
        repo.findOrProvision(subject);
        db.jdbc()
                .update(
                        "update users set commitment_tier = 'medium', commitment_started_at = now(), "
                                + "timezone = 'Europe/Istanbul' where auth_provider_ref = ?",
                        subject);

        User user = repo.findByAuthProviderRef(subject).orElseThrow();

        assertThat(user.commitment())
                .hasValueSatisfying(c -> assertThat(c.tier().name()).isEqualTo("MEDIUM"));
        assertThat(user.timezone().getId()).isEqualTo("Europe/Istanbul");
    }

    @Test
    void simultaneousFirstSignInsCreateOneUser() throws Exception {
        String subject = newSubject();
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<User>> futures = IntStream.range(0, 8)
                    .<Callable<User>>mapToObj(i -> () -> {
                        start.await();
                        return repo.findOrProvision(subject);
                    })
                    .map(executor::submit)
                    .toList();
            start.countDown();
            List<UUID> ids = futures.stream()
                    .map(UserRepoIT::get)
                    .map(User::id)
                    .distinct()
                    .toList();

            assertThat(ids).hasSize(1);
            assertThat(countOf(subject)).isEqualTo(1);
        }
    }

    /**
     * The value of a finished future.
     *
     * @param future a future that completed
     * @return its value
     */
    private static User get(Future<User> future) {
        try {
            return future.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID userWithDetails() {
        UUID user = db.newUser();
        db.jdbc().update("update users set email = 'a@example.com', email_opt_in = true where id = ?", user);
        return user;
    }

    private String column(UUID user, String expression) {
        return db.jdbc()
                .queryForObject(
                        "select coalesce((" + expression + ")::text, 'none') from users where id = ?",
                        String.class,
                        user);
    }

    @Test
    void purgeRemovesTheEmailTheAuthLinkAndTheOptIn() {
        UUID user = userWithDetails();

        assertThat(repo.purge(user)).isTrue();

        assertThat(column(user, "email")).isEqualTo("none");
        assertThat(column(user, "auth_provider_ref")).isEqualTo("none");
        assertThat(column(user, "email_opt_in")).isEqualTo("false");
    }

    @Test
    void purgeMarksTheUserDeletedButKeepsTheRowSoTheirContributionsStayAttributed() {
        UUID user = userWithDetails();

        repo.purge(user);

        assertThat(column(user, "status")).isEqualTo("deleted");
        assertThat(column(user, "id")).isEqualTo(user.toString());
    }

    @Test
    void purgeRemovesTheCreditButKeepsTheSources() {
        UUID user = db.newUser();
        new PackEntryRepo(db.jdbc()).saveTerms(user, "my own speech", new Credit.Named("Rojda"));

        repo.purge(user);

        assertThat(db.jdbc()
                        .queryForObject(
                                "select sources || ' ' || credit_kind || ' ' || coalesce(credit_text, '-') "
                                        + "from volunteer_terms where user_id = ?",
                                String.class,
                                user))
                .isEqualTo("my own speech none -");
    }

    private PackEntryService packs() {
        return new PackEntryService(new PackEntryRepo(db.jdbc()), db.transactions(), Clock.systemUTC());
    }

    private User volunteer() {
        User user = new User(
                db.newUser(),
                "unused",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        packs().acceptTerms(user, "my own speech", new Credit.None());
        return user;
    }

    private Result<EntryError, PackEntry> add(User by, String language, String symbol) {
        var draft = new PackEntry.Sound(
                UUID.randomUUID(), language, by.id(), Instant.EPOCH, Optional.empty(), symbol, SoundClass.VOWEL, "av");
        return packs().save(by, draft);
    }

    private List<UUID> speakersOf(String language) {
        return db.jdbc()
                .queryForList("select user_id from language_speakers where language_code = ?", UUID.class, language);
    }

    @Test
    void afterTheOnlySpeakerIsPurgedTheNextSubmitterBecomesASpeaker() {
        String language = db.newLanguage();
        User gone = volunteer();
        add(gone, language, "a");
        repo.purge(gone.id());
        User next = volunteer();

        assertThat(add(next, language, "e")).isInstanceOf(Result.Ok.class);

        assertThat(speakersOf(language)).containsExactlyInAnyOrder(gone.id(), next.id());
    }

    @Test
    void aLanguageWithOneActiveSpeakerLeftStillRefusesStrangers() {
        String language = db.newLanguage();
        User gone = volunteer();
        add(gone, language, "a");
        new PackEntryRepo(db.jdbc()).addSpeaker(language, volunteer().id());
        repo.purge(gone.id());

        assertThat(add(volunteer(), language, "e")).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(new PackEntryRepo(db.jdbc()).isSpeaker(language, gone.id())).isFalse();
    }

    @Test
    void termsAcceptedWhileAPurgeIsOpenKeepNoCredit() throws Exception {
        UUID user = db.newUser();
        var terms = new PackEntryRepo(db.jdbc());

        boolean stored = whileHeld(
                () -> repo.purge(user), () -> terms.saveTerms(user, "my own speech", new Credit.Named("Rojda")));

        assertThat(stored).isFalse();
        assertThat(creditedRows(user)).isZero();
    }

    @Test
    void aPurgeThatWaitsForNewTermsRemovesTheirCredit() throws Exception {
        UUID user = db.newUser();
        var terms = new PackEntryRepo(db.jdbc());

        boolean purged = whileHeld(
                () -> terms.saveTerms(user, "my own speech", new Credit.Named("Rojda")),
                () -> db.transactions().execute(status -> repo.purge(user)));

        assertThat(purged).isTrue();
        assertThat(creditedRows(user)).isZero();
    }

    private int creditedRows(UUID user) {
        return db.jdbc()
                .queryForObject(
                        "select count(*) from volunteer_terms "
                                + "where user_id = ? and (credit_kind <> 'none' or credit_text is not null)",
                        Integer.class,
                        user);
    }

    /** Commits {@code first} only once {@code second}, on another connection, waits for its locks. */
    private <T> T whileHeld(Runnable first, Callable<T> second) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<T> waiting = db.transactions().execute(status -> {
                first.run();
                int holder = db.jdbc().queryForObject("select pg_backend_pid()", Integer.class);
                Future<T> later = executor.submit(second);
                awaitBlockedBy(holder, later);
                return later;
            });
            return waiting.get();
        }
    }

    private void awaitBlockedBy(int holder, Future<?> waiter) {
        Instant deadline = Instant.now().plusSeconds(10);
        // pg_locks is read live; pg_stat_activity would repeat its first answer for the rest of this transaction.
        String blocked = "select exists (select 1 from pg_locks where not granted and ? = any(pg_blocking_pids(pid)))";
        while (!db.jdbc().queryForObject(blocked, Boolean.class, holder)) {
            if (waiter.isDone() || Instant.now().isAfter(deadline)) {
                throw new AssertionError("the second statement never waited for the first");
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void purgeReturnsFalseForAnUnknownUser() {
        assertThat(repo.purge(UUID.randomUUID())).isFalse();
    }

    @Test
    void purgingTwiceIsHarmless() {
        UUID user = userWithDetails();

        repo.purge(user);

        assertThat(repo.purge(user)).isTrue();
        assertThat(column(user, "status")).isEqualTo("deleted");
    }
}
