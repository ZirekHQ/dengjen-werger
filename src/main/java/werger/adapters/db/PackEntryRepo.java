package werger.adapters.db;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.SoundClass;

/** The pack entries of each language, with the languages, speakers and volunteer terms they depend on. */
public class PackEntryRepo {
    private final JdbcTemplate jdbc;

    public PackEntryRepo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Stores {@code entry} as waiting for review, unless a live entry already holds its language, kind and key. Returns
     * whether it was stored. The conflict target repeats the predicate of the {@code pack_entries_live_key} index.
     */
    public boolean insertIfFree(PackEntry entry) {
        Columns columns = Columns.of(entry);
        return jdbc.update(
                        """
                        insert into pack_entries
                          (id, language_code, kind, key, sound_class, example_word, sounds, example_written,
                           example_said, note, submitter_id, submitted_at)
                        values (?, ?, ?::pack_entry_kind, ?, ?::sound_class, ?, ?, ?, ?, ?, ?, ?)
                        on conflict (language_code, kind, key) where status not in ('rejected', 'superseded')
                        do nothing
                        """,
                        entry.id(),
                        entry.language(),
                        columns.kind(),
                        columns.key(),
                        columns.soundClass(),
                        columns.exampleWord(),
                        Columns.array(columns.sounds()),
                        columns.exampleWritten(),
                        Columns.array(columns.exampleSaid()),
                        entry.note().orElse(null),
                        entry.submitter(),
                        OffsetDateTime.ofInstant(entry.submittedAt(), ZoneOffset.UTC))
                == 1;
    }

    public Optional<EntryView> find(UUID id) {
        return jdbc.query("select * from pack_entries where id = ?", PackEntryRepo::toView, id).stream()
                .findFirst();
    }

    /** The entries of a language in the order they were submitted, without replaced and withdrawn ones. */
    public List<EntryView> list(String language) {
        return jdbc.query("""
                        select * from pack_entries
                        where language_code = ? and status <> 'superseded'
                        order by submitted_at, id
                        """, PackEntryRepo::toView, language);
    }

    /** True only for the one caller that replaces this entry. */
    public boolean supersede(UUID id) {
        return jdbc.update("update pack_entries set status = 'superseded' where id = ? and status <> 'superseded'", id)
                == 1;
    }

    /** Like {@link #supersede}, but a landed entry stays. */
    public boolean withdraw(UUID id) {
        return jdbc.update("""
                        update pack_entries set status = 'superseded'
                        where id = ? and status not in ('landed', 'superseded')
                        """, id) == 1;
    }

    /**
     * The landed entry that row {@code id} is, or else stands in for. Locks the row until the transaction ends, so the
     * answer still holds when the row is superseded.
     */
    public Optional<UUID> landedBehind(UUID id) {
        return jdbc
                .queryForList(
                        "select case when status = 'landed' then id else replaces_landed end "
                                + "from pack_entries where id = ? for no key update",
                        UUID.class,
                        id)
                .stream()
                .filter(Objects::nonNull)
                .findFirst();
    }

    /** Records that row {@code id} stands in for the landed entry {@code landed}. */
    public void standFor(UUID id, UUID landed) {
        jdbc.update("update pack_entries set replaces_landed = ? where id = ?", landed, id);
    }

    /**
     * Gives the entry that {@code standIn} stands in for the status {@code landed} again. Call it inside a transaction,
     * after {@code standIn} has stopped being live. Returns false when another live entry holds the landed entry's key;
     * the caller must then roll back. Returns true when there was nothing to restore.
     */
    public boolean restoreLanded(UUID standIn) {
        try {
            jdbc.update("""
                    update pack_entries set status = 'landed'
                    where id = (select replaces_landed from pack_entries where id = ?) and status = 'superseded'
                    """, standIn);
        } catch (DuplicateKeyException _) {
            return false;
        }
        jdbc.update("update pack_entries set replaces_landed = null where id = ?", standIn);
        return true;
    }

    public boolean createLanguage(Language language, UUID creator) {
        return jdbc.update(
                        "insert into languages (code, name, created_by) values (?, ?, ?) on conflict (code) do nothing",
                        language.code(),
                        language.name(),
                        creator)
                == 1;
    }

    /**
     * Holds the language row until the transaction ends, so two submitters cannot both find the language without a
     * speaker. It holds nothing outside a transaction. Returns false for an unknown language.
     */
    public boolean lockLanguage(String code) {
        return !jdbc.queryForList("select code from languages where code = ? for no key update", String.class, code)
                .isEmpty();
    }

    /** A speaker whose account is deleted does not count. */
    public boolean hasSpeaker(String language) {
        return exists("""
                select exists (select 1 from language_speakers s join users u on u.id = s.user_id
                where s.language_code = ? and u.status <> 'deleted')
                """, language);
    }

    /** A speaker whose account is deleted does not count. */
    public boolean isSpeaker(String language, UUID user) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from language_speakers s join users u on u.id = s.user_id
                where s.language_code = ? and s.user_id = ? and u.status <> 'deleted')
                """, Boolean.class, language, user));
    }

    public void addSpeaker(String language, UUID user) {
        jdbc.update(
                "insert into language_speakers (language_code, user_id) values (?, ?) on conflict do nothing",
                language,
                user);
    }

    public boolean hasTerms(UUID user) {
        return exists("select exists (select 1 from volunteer_terms where user_id = ?)", user);
    }

    /**
     * Stores the terms of an active account, replacing earlier ones. The lock on the account makes a purge wait, or
     * makes this call wait and then see the purged account.
     *
     * @return false, storing nothing, when the account is not active
     */
    public boolean saveTerms(UUID user, String sources, Credit credit) {
        String kind = switch (credit) {
            case Credit.Named _ -> "named";
            case Credit.Alias _ -> "alias";
            case Credit.None _ -> "none";
        };
        String text = switch (credit) {
            case Credit.Named(String name) -> name;
            case Credit.Alias(String alias) -> alias;
            case Credit.None _ -> null;
        };
        return jdbc.update("""
                with account as (
                  select id from users where id = ? and status = 'active' for share
                )
                insert into volunteer_terms (user_id, sources, credit_kind, credit_text)
                select id, ?, ?::credit_kind, ? from account
                on conflict (user_id) do update
                set accepted_at = now(), sources = excluded.sources, credit_kind = excluded.credit_kind,
                    credit_text = excluded.credit_text
                """, user, sources, kind, text) == 1;
    }

    private boolean exists(String sql, Object argument) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, argument));
    }

    /** The kind-specific columns; those of the other kind stay NULL, as the payload CHECK requires. */
    private record Columns(
            String kind,
            String key,
            String soundClass,
            String exampleWord,
            List<String> sounds,
            String exampleWritten,
            List<String> exampleSaid) {
        static Columns of(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Sound sound ->
                    new Columns(
                            "sound",
                            sound.symbol(),
                            sound.soundClass().name().toLowerCase(Locale.ROOT),
                            sound.exampleWord(),
                            null,
                            null,
                            null);
                case PackEntry.Spelling spelling ->
                    new Columns(
                            "spelling",
                            spelling.letters(),
                            null,
                            null,
                            spelling.sounds(),
                            spelling.exampleWritten(),
                            spelling.exampleSaid());
            };
        }

        private static String[] array(List<String> texts) {
            return texts == null ? null : texts.toArray(String[]::new);
        }
    }

    private static EntryView toView(ResultSet row, int rowNum) throws SQLException {
        PackEntry entry = "sound".equals(row.getString("kind")) ? toSound(row) : toSpelling(row);
        return new EntryView(
                entry, PackEntryStatus.valueOf(row.getString("status").toUpperCase(Locale.ROOT)));
    }

    private static PackEntry toSound(ResultSet row) throws SQLException {
        return new PackEntry.Sound(
                row.getObject("id", UUID.class),
                row.getString("language_code"),
                row.getObject("submitter_id", UUID.class),
                row.getObject("submitted_at", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(row.getString("note")),
                row.getString("key"),
                SoundClass.valueOf(row.getString("sound_class").toUpperCase(Locale.ROOT)),
                row.getString("example_word"));
    }

    private static PackEntry toSpelling(ResultSet row) throws SQLException {
        return new PackEntry.Spelling(
                row.getObject("id", UUID.class),
                row.getString("language_code"),
                row.getObject("submitter_id", UUID.class),
                row.getObject("submitted_at", OffsetDateTime.class).toInstant(),
                Optional.ofNullable(row.getString("note")),
                row.getString("key"),
                strings(row.getArray("sounds")),
                row.getString("example_written"),
                strings(row.getArray("example_said")));
    }

    private static List<String> strings(Array array) throws SQLException {
        return List.of((String[]) array.getArray());
    }
}
