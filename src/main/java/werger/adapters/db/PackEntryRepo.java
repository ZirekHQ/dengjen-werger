package werger.adapters.db;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.ListedLanguage;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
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

    /**
     * The entries of a language in the order they were submitted, without replaced and withdrawn ones. An entry names
     * the one it is left out for only while it is confirmed and unlanded and the other is still confirmed or landed.
     */
    public List<EntryView> list(String language) {
        return jdbc.query("""
                        select e.*, w.key as winner_letters, w.example_written as winner_written
                        from pack_entries e
                        left join pack_entries w
                          on w.id = e.left_out_for and e.status in ('approved', 'one_speaker') and not e.landed
                          and coalesce(w.superseded_from, w.status) <> 'rejected'
                          and (w.landed or w.status in ('approved', 'one_speaker'))
                        where e.language_code = ? and e.status <> 'superseded'
                        order by e.submitted_at, e.id
                        """, PackEntryRepo::toListed, language);
    }

    /** Each left-out entry of {@code language} with the one that had its line, as the last run stored it. */
    public Map<UUID, UUID> leftOut(String language) {
        return jdbc
                .query(
                        "select id, left_out_for from pack_entries where language_code = ? and left_out_for is not null",
                        (row, rowNum) ->
                                Map.entry(row.getObject("id", UUID.class), row.getObject("left_out_for", UUID.class)),
                        language)
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Replaces what the last run of {@code language} left out, each entry with the one that has its line. */
    public void storeLeftOut(String language, Map<UUID, UUID> inFavor) {
        jdbc.update("""
                update pack_entries set left_out_for = null
                where language_code = ? and left_out_for is not null
                """, language);
        inFavor.forEach(
                (out, winner) -> jdbc.update("update pack_entries set left_out_for = ? where id = ?", winner, out));
    }

    private static EntryView toListed(ResultSet row, int rowNum) throws SQLException {
        EntryView view = toView(row, rowNum);
        String letters = row.getString("winner_letters");
        return letters == null ? view : view.leftOutFor(new EntryView.Holder(letters, row.getString("winner_written")));
    }

    /** True only for the one caller that replaces this entry. */
    public boolean supersede(UUID id) {
        return jdbc.update("""
                        update pack_entries set superseded_from = status, status = 'superseded'
                        where id = ? and status <> 'superseded'
                        """, id) == 1;
    }

    /** Like {@link #supersede}, but an entry in the pack stays. */
    public boolean withdraw(UUID id) {
        return jdbc.update("""
                        update pack_entries set superseded_from = status, status = 'superseded'
                        where id = ? and not landed and status <> 'superseded'
                        """, id) == 1;
    }

    /**
     * The entry in the pack that row {@code id} is, or else stands in for. Locks the row until the transaction ends, so
     * the answer still holds when the row is superseded.
     */
    public Optional<UUID> landedBehind(UUID id) {
        return jdbc
                .queryForList(
                        "select case when landed then id else replaces_landed end "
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

    public void recordReplacement(UUID id, UUID replaced) {
        jdbc.update("update pack_entries set supersedes = ? where id = ?", replaced, id);
    }

    /** The languages with an entry, any of which a lost run may have left to propose or to close. */
    public List<String> languagesWithEntries() {
        return jdbc.queryForList(
                "select distinct language_code from pack_entries order by language_code", String.class);
    }

    public List<String> languagesOf(UUID user) {
        return jdbc.queryForList(
                "select distinct language_code from pack_entries where submitter_id = ? order by language_code",
                String.class,
                user);
    }

    /**
     * Gives the entry that {@code standIn} stands in for the status it had when it was superseded. A {@code standIn} that
     * has landed itself restores nothing. Call it inside a transaction, after {@code standIn} has stopped being live.
     * Returns false when another live entry holds the key to be restored; the caller must then roll back. Returns true
     * when there was nothing to restore.
     */
    public boolean restoreLanded(UUID standIn) {
        try {
            jdbc.update("""
                    update pack_entries set status = superseded_from, superseded_from = null
                    where id = (select replaces_landed from pack_entries where id = ? and not landed)
                      and status = 'superseded'
                    """, standIn);
        } catch (DuplicateKeyException _) {
            return false;
        }
        jdbc.update("update pack_entries set replaces_landed = null where id = ?", standIn);
        return true;
    }

    public Optional<ReviewState> reviewState(UUID id) {
        return jdbc
                .query(
                        "select status, overridden_by, review_round, landed from pack_entries where id = ?",
                        PackEntryRepo::toReviewState,
                        id)
                .stream()
                .findFirst();
    }

    /**
     * Records a verdict on one round of an entry. Returns false when the round already has a verdict or the reviewer has
     * reviewed the entry before. Throws if the reviewer is an author of it: a trigger is the backstop.
     */
    public boolean addReview(UUID id, int round, UUID reviewer, ReviewVerdict verdict, Optional<String> comment) {
        return jdbc.update("""
                        insert into pack_entry_reviews (entry_id, review_round, reviewer_id, verdict, comment)
                        values (?, ?, ?, ?::review_verdict, ?)
                        on conflict do nothing
                        """, id, round, reviewer, sqlName(verdict), comment.orElse(null)) == 1;
    }

    /** True when the verdict of the newest reviewed round of the entry is a rejection. */
    public boolean lastVerdictRejects(UUID id) {
        return jdbc.queryForList("""
                        select verdict = 'rejected' from pack_entry_reviews
                        where entry_id = ? order by review_round desc limit 1
                        """, Boolean.class, id).contains(true);
    }

    /** True only while the entry still stands at {@code from}, so a concurrent change is never overwritten. */
    public boolean move(UUID id, ReviewState from, ReviewState to) {
        return jdbc.update(
                        """
                        update pack_entries
                        set status = ?::pack_entry_status, one_speaker = ?, overridden_by = ?, review_round = ?
                        where id = ? and status = ?::pack_entry_status and one_speaker = ? and review_round = ?
                          and landed = ?
                        """,
                        sqlName(to.status()),
                        to.oneSpeaker(),
                        to.overriddenBy().orElse(null),
                        to.round(),
                        id,
                        sqlName(from.status()),
                        from.oneSpeaker(),
                        from.round(),
                        from.landed())
                == 1;
    }

    /** The submitters of the entries {@code ids} and of every entry they replaced, directly or through others. */
    public Set<UUID> authorsOf(List<UUID> ids) {
        return Set.copyOf(jdbc.queryForList(
                "select pack_entry_authors(e.id) from unnest(?::uuid[]) as e(id)", UUID.class, (Object)
                        ids.stream().map(UUID::toString).toArray(String[]::new)));
    }

    /** The oldest waiting entry of the language that {@code reviewer} neither reviewed nor is an author of. */
    public Optional<EntryView> oldestPendingFor(String language, UUID reviewer) {
        return jdbc.query("""
                        select * from pack_entries e
                        where language_code = ? and status = 'pending_review'
                          and ? not in (select pack_entry_authors(e.id))
                          and not exists
                            (select 1 from pack_entry_reviews r where r.entry_id = e.id and r.reviewer_id = ?)
                        order by submitted_at, id
                        limit 1
                        """, PackEntryRepo::toView, language, reviewer, reviewer).stream()
                .findFirst();
    }

    /** The entry that keeps {@link #restoreLanded} from restoring what {@code standIn} stands in for. */
    public Optional<UUID> holderOfLandedKey(UUID standIn) {
        return jdbc.queryForList("""
                        select h.id from pack_entries s
                        join pack_entries l on l.id = s.replaces_landed
                        join pack_entries h
                          on h.language_code = l.language_code and h.kind = l.kind and h.key = l.key
                        where s.id = ? and not s.landed and l.superseded_from <> 'rejected'
                          and h.id not in (s.id, l.id) and h.status not in ('rejected', 'superseded')
                        """, UUID.class, standIn).stream().findFirst();
    }

    /** Every entry of a language, whatever its status, in the order they were submitted. */
    public List<PackRow> packRows(String language) {
        return jdbc.query(
                "select * from pack_entries where language_code = ? order by submitted_at, id",
                PackEntryRepo::toRow,
                language);
    }

    /** The volunteer terms of everyone who submitted an entry of the language, replaced entries included. */
    public List<Contributor> contributors(String language) {
        return jdbc.query("""
                        select t.user_id, t.sources, t.credit_kind, t.credit_text from volunteer_terms t
                        where exists (select 1 from pack_entries e
                                      where e.submitter_id = t.user_id and e.language_code = ?)
                        order by t.user_id
                        """, PackEntryRepo::toContributor, language);
    }

    /** The volunteer terms of the user, empty before they accept them. */
    public Optional<Contributor> terms(UUID user) {
        return jdbc
                .query(
                        "select user_id, sources, credit_kind, credit_text from volunteer_terms where user_id = ?",
                        PackEntryRepo::toContributor,
                        user)
                .stream()
                .findFirst();
    }

    /** Every language by name and then code. A suspended or deleted account speaks none. */
    public List<ListedLanguage> languages(UUID user) {
        return jdbc.query(
                """
                select l.code, l.name,
                  exists (select 1 from language_speakers s join users u on u.id = s.user_id
                          where s.language_code = l.code and s.user_id = ? and u.status = 'active') as speaker
                from languages l order by l.name, l.code
                """,
                (row, _) -> new ListedLanguage(row.getString("code"), row.getString("name"), row.getBoolean("speaker")),
                user);
    }

    /** The key of the voice a language without its own is heard in. */
    public Optional<String> baseVoice(String language) {
        return jdbc.queryForList("select base_voice from languages where code = ?", String.class, language).stream()
                .filter(Objects::nonNull)
                .findFirst();
    }

    public void setBaseVoice(String language, String key) {
        jdbc.update("update languages set base_voice = ? where code = ?", key, language);
    }

    public boolean hasLanguage(String code) {
        return exists("select exists (select 1 from languages where code = ?)", code);
    }

    /**
     * The rows of {@link #packRows}, locked until the transaction ends. The newest submitted come first: a review or a
     * withdrawal of a change locks the change before the landed entry it stands in for, and the same order here avoids
     * a deadlock.
     */
    public List<PackRow> lockRows(String language) {
        return lockUntilComplete(language, lockOnce(language).size());
    }

    // A locking statement does not return rows committed while it waits. Rows are never deleted, so a pass that finds
    // no more of them than the one before has them all.
    private List<PackRow> lockUntilComplete(String language, int seen) {
        List<PackRow> rows = lockOnce(language);
        return rows.size() == seen ? rows : lockUntilComplete(language, rows.size());
    }

    private List<PackRow> lockOnce(String language) {
        return jdbc.query(
                "select * from pack_entries where language_code = ? order by submitted_at desc, id for no key update",
                PackEntryRepo::toRow,
                language);
    }

    /** Writes what settling decides about one row: status, landed and the entry it stands in for. */
    public void store(PackRow row) {
        jdbc.update(
                """
                update pack_entries
                set status = ?::pack_entry_status, superseded_from = ?::pack_entry_status, landed = ?,
                    replaces_landed = ?
                where id = ?
                """,
                sqlName(row.state().status()),
                row.supersededFrom().map(PackEntryRepo::sqlName).orElse(null),
                row.state().landed(),
                row.replaces().orElse(null),
                row.entry().id());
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

    /** A speaker whose account is suspended or deleted does not count. */
    public boolean hasSpeaker(String language) {
        return exists("""
                select exists (select 1 from language_speakers s join users u on u.id = s.user_id
                where s.language_code = ? and u.status = 'active')
                """, language);
    }

    /** A speaker whose account is suspended or deleted does not count. */
    public boolean isSpeaker(String language, UUID user) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from language_speakers s join users u on u.id = s.user_id
                where s.language_code = ? and s.user_id = ? and u.status = 'active')
                """, Boolean.class, language, user));
    }

    /** Returns whether the user was not a speaker of the language before. */
    public boolean addSpeaker(String language, UUID user) {
        return jdbc.update(
                        "insert into language_speakers (language_code, user_id) values (?, ?) on conflict do nothing",
                        language,
                        user)
                == 1;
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

    private static String sqlName(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static PackEntryStatus status(ResultSet row) throws SQLException {
        return PackEntryStatus.valueOf(row.getString("status").toUpperCase(Locale.ROOT));
    }

    private static ReviewState toReviewState(ResultSet row, int rowNum) throws SQLException {
        return new ReviewState(
                status(row),
                Optional.ofNullable(row.getObject("overridden_by", UUID.class)),
                row.getInt("review_round"),
                row.getBoolean("landed"));
    }

    private static EntryView toView(ResultSet row, int rowNum) throws SQLException {
        PackEntry entry = "sound".equals(row.getString("kind")) ? toSound(row) : toSpelling(row);
        return new EntryView(entry, status(row), row.getBoolean("one_speaker"));
    }

    private static PackRow toRow(ResultSet row, int rowNum) throws SQLException {
        return new PackRow(
                toView(row, rowNum).entry(),
                toReviewState(row, rowNum),
                Optional.ofNullable(row.getObject("replaces_landed", UUID.class)),
                Optional.ofNullable(row.getObject("supersedes", UUID.class)),
                Optional.ofNullable(row.getString("superseded_from"))
                        .map(name -> PackEntryStatus.valueOf(name.toUpperCase(Locale.ROOT))));
    }

    private static Contributor toContributor(ResultSet row, int rowNum) throws SQLException {
        String text = row.getString("credit_text");
        Credit credit = switch (row.getString("credit_kind")) {
            case "named" -> new Credit.Named(text);
            case "alias" -> new Credit.Alias(text);
            default -> new Credit.None();
        };
        return new Contributor(row.getObject("user_id", UUID.class), row.getString("sources"), credit);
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
