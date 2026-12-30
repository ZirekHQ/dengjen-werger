package werger.adapters.db;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.domain.Commitment;
import werger.domain.CommitmentTier;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;

/** Users as the sign-in provider knows them, keyed by the provider's stable subject. */
public class UserRepo {
    private final JdbcTemplate jdbc;

    /**
     * Reads and writes users through {@code jdbc}.
     *
     * @param jdbc the pooled connection to the werger database
     */
    public UserRepo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Creates an active contributor with this provider subject, unless one exists. Waits only while another transaction
     * has an uncommitted change of this subject: an insert of it, or a {@link #purge} that has already cleared it.
     *
     * @param authProviderRef the {@code sub} claim of the sign-in token
     */
    public void provision(String authProviderRef) {
        jdbc.update(
                "insert into users (auth_provider_ref) values (?) on conflict (auth_provider_ref) do nothing",
                authProviderRef);
    }

    /**
     * When this provider subject last deleted an account.
     *
     * @param authProviderRef the {@code sub} claim of the sign-in token
     * @return the time of the deletion, or empty if the subject never deleted an account
     */
    public Optional<Instant> findDeletion(String authProviderRef) {
        return jdbc
                .queryForList(
                        "select deleted_at from account_deletions where subject_hash = sha256(convert_to(?, 'UTF8'))",
                        OffsetDateTime.class,
                        authProviderRef)
                .stream()
                .findFirst()
                .map(OffsetDateTime::toInstant);
    }

    /**
     * The user with this provider subject, if they have signed in before.
     *
     * @param authProviderRef the {@code sub} claim of the sign-in token
     * @return the user, or empty if none has this subject
     */
    public Optional<User> findByAuthProviderRef(String authProviderRef) {
        return jdbc.query("select * from users where auth_provider_ref = ?", UserRepo::toUser, authProviderRef).stream()
                .findFirst();
    }

    /**
     * Keeps both accounts, which may be the same one, from being purged until the transaction ends. A purge that is
     * already running is waited for. It holds nothing outside a transaction.
     *
     * @param actor the account that saves
     * @param other another account the save writes for
     * @return false when the account of {@code actor} is deleted
     */
    public boolean lockUnlessDeleted(UUID actor, UUID other) {
        // Share locks: a purge's "for update" waits for them, and they wait for it. The id order matches for all
        // callers.
        return !jdbc.queryForList(
                        "select id = ? and status = 'deleted' from users where id in (?, ?) order by id for share",
                        Boolean.class,
                        actor,
                        actor,
                        other)
                .contains(true);
    }

    /**
     * Strips the personal details and marks the account deleted, keeping the row so contributions stay attributed.
     * The volunteer's credit becomes none; their sources stay, because a published pack names them. Also records a hash
     * of the provider subject with the time, for {@link #findDeletion}, and the subject itself until its sign-in record
     * is deleted. Purging twice is harmless.
     *
     * <p>Call it in a transaction, so that no request sees one change without the others.
     *
     * @param id the user to purge
     * @return false only when no such user exists
     */
    public boolean purge(UUID id) {
        recordDeletion(id);
        recordSignInRemoval(id);
        int rows = jdbc.update("""
                update users
                set email = null, email_opt_in = false, auth_provider_ref = null, status = 'deleted'
                where id = ?
                """, id);
        jdbc.update("update volunteer_terms set credit_kind = 'none', credit_text = null where user_id = ?", id);
        return rows == 1;
    }

    private void recordSignInRemoval(UUID id) {
        jdbc.update("""
                insert into sign_in_removals (subject)
                select auth_provider_ref from users
                where id = ? and auth_provider_ref is not null
                on conflict (subject) do nothing
                """, id);
    }

    private void recordDeletion(UUID id) {
        // Locked in its own statement, so that the recorded time is not from before a wait for the lock,
        // and purge's later statements see the terms committed during that wait.
        jdbc.queryForList("select id from users where id = ? for update", UUID.class, id);
        jdbc.update("""
                insert into account_deletions (subject_hash, deleted_at)
                select sha256(convert_to(auth_provider_ref, 'UTF8')), clock_timestamp()
                from users
                where id = ? and auth_provider_ref is not null
                on conflict (subject_hash) do update
                set deleted_at = greatest(account_deletions.deleted_at, excluded.deleted_at)
                """, id);
    }

    /**
     * Maps one {@code users} row to a {@link User}.
     *
     * @param row the result set positioned on the row
     * @param rowNumber unused
     * @return the user the row holds
     * @throws SQLException if a column cannot be read
     */
    private static User toUser(ResultSet row, int rowNumber) throws SQLException {
        String tier = row.getString("commitment_tier");
        OffsetDateTime startedAt = row.getObject("commitment_started_at", OffsetDateTime.class);
        Optional<Commitment> commitment = tier == null || startedAt == null
                ? Optional.empty()
                : Optional.of(
                        new Commitment(CommitmentTier.valueOf(tier.toUpperCase(Locale.ROOT)), startedAt.toInstant()));
        return new User(
                row.getObject("id", UUID.class),
                row.getString("auth_provider_ref"),
                Role.valueOf(row.getString("role").toUpperCase(Locale.ROOT)),
                UserStatus.valueOf(row.getString("status").toUpperCase(Locale.ROOT)),
                ZoneId.of(row.getString("timezone")),
                commitment,
                Optional.ofNullable(row.getString("email")),
                row.getBoolean("email_opt_in"));
    }
}
