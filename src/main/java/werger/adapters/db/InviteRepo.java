package werger.adapters.db;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.domain.Invite;

/** The invitation links, one per token. */
public class InviteRepo {
    private final JdbcTemplate jdbc;

    public InviteRepo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean languageExists(String code) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("select exists (select 1 from languages where code = ?)", Boolean.class, code));
    }

    /**
     * Holds the speaker's membership of the language until the transaction ends, so that a second caller for the same
     * speaker and language waits. It holds nothing outside a transaction.
     */
    public void lockSpeaker(String language, UUID user) {
        jdbc.queryForList(
                "select user_id from language_speakers where language_code = ? and user_id = ? for no key update",
                UUID.class,
                language,
                user);
    }

    /** How many links of this speaker to the language are unused and not expired at {@code now}. */
    public int openLinks(String language, UUID inviter, Instant now) {
        return Objects.requireNonNull(jdbc.queryForObject(
                """
                select count(*) from language_invites
                where language_code = ? and inviter_id = ? and accepted_by is null and expires_at > ?
                """, Integer.class, language, inviter, OffsetDateTime.ofInstant(now, ZoneOffset.UTC)));
    }

    public void create(String token, String language, UUID inviter, Instant expiresAt) {
        jdbc.update(
                "insert into language_invites (token, language_code, inviter_id, expires_at) values (?, ?, ?, ?)",
                token,
                language,
                inviter,
                OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
    }

    /**
     * Holds the account until the transaction ends, so that it cannot be suspended or purged meanwhile. It holds nothing
     * outside a transaction.
     *
     * @return false when the account is not active
     */
    public boolean lockActiveAccount(UUID user) {
        return !jdbc.queryForList("select id from users where id = ? and status = 'active' for share", UUID.class, user)
                .isEmpty();
    }

    /**
     * The link with this token, if its sender's account is active. Holds the link and the sender's account until the
     * transaction ends, so a second caller waits and then reads what the first one did, and the sender cannot be
     * suspended or purged meanwhile. It holds nothing outside a transaction.
     */
    public Optional<Invite> lock(String token) {
        return jdbc.query("""
                        select i.language_code, i.inviter_id, i.expires_at, i.accepted_by
                        from language_invites i join users u on u.id = i.inviter_id
                        where i.token = ? and u.status = 'active'
                        for no key update of i for share of u
                        """, InviteRepo::toInvite, token).stream().findFirst();
    }

    public void markAccepted(String token, UUID user) {
        jdbc.update("update language_invites set accepted_by = ? where token = ?", user, token);
    }

    private static Invite toInvite(ResultSet row, int rowNum) throws SQLException {
        return new Invite(
                row.getString("language_code"),
                row.getObject("inviter_id", UUID.class),
                row.getObject("expires_at", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(row.getObject("accepted_by", UUID.class)));
    }
}
