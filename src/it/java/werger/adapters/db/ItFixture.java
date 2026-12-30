package werger.adapters.db;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import werger.domain.Submission;

/** Opens the integration database and removes every row a test created, keyed by one adapter name. */
public final class ItFixture implements AutoCloseable {
    private final String adapter;
    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    // A purged user loses the auth ref that cleanup matches on, so created users are also remembered by id.
    private final List<UUID> createdUsers = new ArrayList<>();
    private final List<String> subjects = new ArrayList<>();

    private ItFixture(String adapter, HikariDataSource pool) {
        this.adapter = adapter;
        this.pool = pool;
        this.jdbc = new JdbcTemplate(pool);
    }

    // GitHub passes secrets as empty strings on fork PRs, so a non-empty check is needed, not mere presence.
    private static boolean hasCredentials() {
        return List.of("DB_HOST", "DB_USER", "DB_PASSWORD", "DB_NAME").stream().allMatch(name -> {
            String value = System.getenv(name);
            return value != null && !value.isEmpty();
        });
    }

    public static ItFixture open(String adapter) {
        assumeTrue(hasCredentials(), "set DB_HOST, DB_PORT, DB_USER, DB_PASSWORD, DB_NAME to run against Postgres");
        return new ItFixture(adapter, Db.pooledFromEnv());
    }

    public TransactionTemplate transactions() {
        return new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    public static String packLockNamespace() {
        return AdvisoryPackLock.NAMESPACE;
    }

    public DataSource pool() {
        return pool;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    public UUID newUser() {
        return newUser("active");
    }

    public UUID newUser(String status) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "insert into users (id, auth_provider_ref, status) values (?, ?, ?::user_status)",
                id,
                newSubject(),
                status);
        remember(id);
        return id;
    }

    /** A sign-in subject whose account and recorded deletion the clean-up removes. */
    public String newSubject() {
        String subject = adapter + "-" + UUID.randomUUID();
        subjects.add(subject);
        return subject;
    }

    /** Lets the clean-up remove a user the code under test created, even after a purge. */
    public void remember(UUID user) {
        createdUsers.add(user);
    }

    /** A language only this fixture uses, so queries scoped to it see no rows another test or a person made. */
    public String newLanguage() {
        String code = "x-" + adapter + "-" + UUID.randomUUID();
        jdbc.update("insert into languages (code, name) values (?, ?)", code, adapter);
        return code;
    }

    public UUID newItem() {
        UUID id = UUID.randomUUID();
        jdbc.update(
                "insert into work_items (id, source_adapter, external_id, language_code, source_text) "
                        + "values (?, ?, ?, 'kmr', 'OK')",
                id,
                adapter,
                "ext-" + id);
        return id;
    }

    /** A new item already waiting for review: a submission by {@code submitter}, linked from the item. */
    public Submission pendingSubmission(UUID submitter, Instant submittedAt) {
        UUID item = newItem();
        UUID submission = UUID.randomUUID();
        jdbc.update(
                "insert into submissions (id, work_item_id, submitter_id, proposed_translation, submitted_at) "
                        + "values (?, ?, ?, 'x', ?)",
                submission,
                item,
                submitter,
                OffsetDateTime.ofInstant(submittedAt, ZoneOffset.UTC));
        jdbc.update(
                "update work_items set status = 'pending_review', pending_submission_id = ? where id = ?",
                submission,
                item);
        return new Submission(submission, item, submitter, "x", submittedAt);
    }

    /** Returns once a statement waits for a lock the caller's transaction holds; fails if {@code waiter} ends first. */
    public void awaitBlockedByThisTransaction(Future<?> waiter) {
        Instant deadline = Instant.now().plusSeconds(10);
        String blocked = "select exists (select 1 from pg_locks "
                + "where not granted and pg_backend_pid() = any(pg_blocking_pids(pid)))";
        while (!jdbc.queryForObject(blocked, Boolean.class)) {
            if (waiter.isDone() || Instant.now().isAfter(deadline)) {
                throw new AssertionError("nothing waited for this transaction");
            }
            Thread.onSpinWait();
        }
    }

    public String statusOf(UUID item) {
        return jdbc.queryForObject("select status::text from work_items where id = ?", String.class, item);
    }

    @Override
    public void close() {
        try {
            createdUsers.forEach(this::deletePackRows);
            createdUsers.forEach(user -> jdbc.update(
                    "delete from pack_hand_rules where language_code in "
                            + "(select code from languages where created_by = ?)",
                    user));
            // Only after every user's entries are gone: one user's entry can sit in another's language.
            createdUsers.forEach(user -> jdbc.update("delete from languages where created_by = ?", user));
            jdbc.update("delete from pack_hand_rules where language_code like ?", "x-" + adapter + "-%");
            String ownedItems = "select id from work_items where source_adapter = ?";
            jdbc.update("update work_items set pending_submission_id = null where source_adapter = ?", adapter);
            jdbc.update(
                    "delete from points_ledger where submission_id in (select id from submissions where work_item_id in ("
                            + ownedItems + "))",
                    adapter);
            jdbc.update(
                    "delete from reviews where submission_id in (select id from submissions where work_item_id in ("
                            + ownedItems + "))",
                    adapter);
            jdbc.update("delete from submissions where work_item_id in (" + ownedItems + ")", adapter);
            jdbc.update("delete from work_items where source_adapter = ?", adapter);
            String ownedFixes = "select id from pronunciation_fixes where submitter_id in "
                    + "(select id from users where auth_provider_ref like ?)";
            jdbc.update("delete from pronunciation_fix_reviews where fix_id in (" + ownedFixes + ")", adapter + "-%");
            jdbc.update("delete from pronunciation_fixes where id in (" + ownedFixes + ")", adapter + "-%");
            jdbc.update("delete from users where auth_provider_ref like ?", adapter + "-%");
            jdbc.update("delete from languages where code like ?", "x-" + adapter + "-%");
            createdUsers.forEach(this::deleteWithTheirFixes);
            subjects.forEach(subject -> jdbc.update("delete from sign_in_removals where subject = ?", subject));
            subjects.forEach(subject -> jdbc.update(
                    "delete from account_deletions where subject_hash = sha256(convert_to(?, 'UTF8'))", subject));
        } finally {
            pool.close();
        }
    }

    private void deletePackRows(UUID user) {
        jdbc.update(
                "delete from pack_entry_reviews where reviewer_id = ? or entry_id in "
                        + "(select id from pack_entries where submitter_id = ?)",
                user,
                user);
        jdbc.update(
                "update pack_entries set replaces_landed = null where replaces_landed in "
                        + "(select id from pack_entries where submitter_id = ?)",
                user);
        jdbc.update(
                "update pack_entries set supersedes = null where supersedes in "
                        + "(select id from pack_entries where submitter_id = ?)",
                user);
        jdbc.update("delete from pack_entries where submitter_id = ?", user);
        jdbc.update("delete from language_speakers where user_id = ?", user);
        jdbc.update("delete from language_invites where inviter_id = ? or accepted_by = ?", user, user);
        jdbc.update("delete from volunteer_terms where user_id = ?", user);
        jdbc.update("delete from pack_hand_rules where confirmed_by = ?", user);
    }

    // A purged user has no auth_provider_ref, so the adapter-prefix clean-up above cannot reach their fixes.
    private void deleteWithTheirFixes(UUID user) {
        String theirFixes = "select id from pronunciation_fixes where submitter_id = ?";
        jdbc.update("delete from pronunciation_fix_reviews where fix_id in (" + theirFixes + ")", user);
        jdbc.update("delete from pronunciation_fixes where submitter_id = ?", user);
        jdbc.update("delete from users where id = ?", user);
    }
}
