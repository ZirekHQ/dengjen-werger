package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.domain.User;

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

    @Test
    void anUnknownSubjectIsNotFound() {
        assertThat(repo.findByAuthProviderRef(db.newSubject())).isEmpty();
    }

    @Test
    void aStoredCommitmentIsRead() {
        String subject = db.newSubject();
        repo.provision(subject);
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

    private UUID signedUp(String subject) {
        repo.provision(subject);
        UUID user = repo.findByAuthProviderRef(subject).orElseThrow().id();
        db.remember(user);
        return user;
    }

    @Test
    void purgeRecordsOnlyAHashOfTheSubjectAndTheTime() throws Exception {
        String subject = db.newSubject();
        Instant before = databaseTime();

        repo.purge(signedUp(subject));

        assertThat(repo.findDeletion(subject).orElseThrow()).isBetween(before, databaseTime());
        assertThat(db.jdbc()
                        .queryForObject(
                                "select count(*) from account_deletions where subject_hash = ?",
                                Integer.class,
                                sha256(subject)))
                .isEqualTo(1);
        assertThat(db.jdbc()
                        .queryForList(
                                "select column_name from information_schema.columns "
                                        + "where table_schema = current_schema() and table_name = 'account_deletions'",
                                String.class))
                .containsExactlyInAnyOrder("subject_hash", "deleted_at");
    }

    private static byte[] sha256(String text) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }

    /** An open contribution holds this lock on its author's row, through the foreign key. */
    private void holdLikeAnOpenContribution(UUID user) {
        db.jdbc().queryForList("select id from users where id = ? for key share", UUID.class, user);
    }

    @Test
    void aPurgeThatWaitsForTheUserRowRecordsATimeAfterTheWait() throws Exception {
        String subject = db.newSubject();
        UUID user = signedUp(subject);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Future<Boolean>> purge = new AtomicReference<>();
            Instant duringTheWait = db.transactions().execute(_ -> {
                holdLikeAnOpenContribution(user);
                purge.set(executor.submit(() -> db.transactions().execute(_ -> repo.purge(user))));
                db.awaitBlockedByThisTransaction(purge.get());
                return databaseTime();
            });

            assertThat(purge.get().get()).isTrue();
            assertThat(repo.findDeletion(subject).orElseThrow()).isAfter(duringTheWait);
        }
    }

    private Instant databaseTime() {
        return db.jdbc()
                .queryForObject("select clock_timestamp()", OffsetDateTime.class)
                .toInstant();
    }

    @Test
    void aPurgeNeverMovesTheRecordedDeletionTimeBack() throws Exception {
        String subject = db.newSubject();
        UUID user = signedUp(subject);
        db.jdbc()
                .update(
                        "insert into account_deletions (subject_hash, deleted_at) "
                                + "values (?, clock_timestamp() + interval '1 hour')",
                        sha256(subject));
        Instant recorded = repo.findDeletion(subject).orElseThrow();

        repo.purge(user);

        assertThat(repo.findDeletion(subject)).contains(recorded);
    }

    @Test
    void deletingANewAccountOfTheSameSubjectMovesTheTimeForward() {
        String subject = db.newSubject();
        repo.purge(signedUp(subject));
        Instant first = repo.findDeletion(subject).orElseThrow();

        repo.purge(signedUp(subject));

        assertThat(repo.findDeletion(subject).orElseThrow()).isAfter(first);
    }

    @Test
    void aRolledBackPurgeRecordsNoDeletion() {
        String subject = db.newSubject();
        UUID user = signedUp(subject);

        db.transactions().executeWithoutResult(status -> {
            repo.purge(user);
            status.setRollbackOnly();
        });

        assertThat(repo.findDeletion(subject)).isEmpty();
        assertThat(repo.findByAuthProviderRef(subject)).isPresent();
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
