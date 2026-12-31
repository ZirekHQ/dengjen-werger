package werger.adapters.db;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.SoundClass;

/**
 * The rules a maintainer adds to eDeng by hand. A row waits until a maintainer confirms it or a run finds its sound in
 * eDeng.
 */
public class HandRuleRepo {
    private final JdbcTemplate jdbc;

    public HandRuleRepo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Lists {@code rule} as waiting. A rule the language already has waits again if it was found in eDeng. */
    public void add(String language, HandRule rule) {
        switch (rule) {
            case HandRule.Letters(String letters, List<String> sounds) ->
                insert(language, "spelling", letters, sounds.toArray(String[]::new), null);
            case HandRule.Phoneme(String symbol, SoundClass soundClass) ->
                insert(language, "sound", symbol, null, soundClass.name().toLowerCase(Locale.ROOT));
        }
    }

    // An upsert locks the stored row even when it changes nothing, so a confirmation would wait for the run.
    private void insert(String language, String kind, String key, String[] sounds, String soundClass) {
        jdbc.update("""
                update pack_hand_rules set found_at = null
                where language_code = ? and kind = ?::pack_entry_kind and key = ?
                and sounds is not distinct from ?::text[] and sound_class is not distinct from ?::sound_class
                and found_at is not null
                """, language, kind, key, sounds, soundClass);
        jdbc.update("""
                insert into pack_hand_rules (language_code, kind, key, sounds, sound_class)
                values (?, ?::pack_entry_kind, ?, ?, ?::sound_class)
                on conflict (language_code, kind, key, sounds, sound_class) do nothing
                """, language, kind, key, sounds, soundClass);
    }

    /** Records that eDeng holds the listed rule, so it stops waiting. */
    public void markFound(UUID id) {
        jdbc.update("update pack_hand_rules set found_at = now() where id = ? and found_at is null", id);
    }

    /** Every rule of the language, confirmed or not. */
    public List<ListedHandRule> stored(String language) {
        return jdbc.query("select * from pack_hand_rules where language_code = ?", HandRuleRepo::toListed, language);
    }

    /** The rules of all languages that wait for a maintainer, oldest first. */
    public List<ListedHandRule> waiting() {
        return jdbc.query("""
                select * from pack_hand_rules where confirmed_at is null and found_at is null
                order by listed_at, language_code, kind, key, id
                """, HandRuleRepo::toListed);
    }

    /** The rules of the language that wait for a maintainer. */
    public Set<HandRule> waiting(String language) {
        return jdbc
                .query(
                        "select * from pack_hand_rules"
                                + " where language_code = ? and confirmed_at is null and found_at is null",
                        HandRuleRepo::toListed,
                        language)
                .stream()
                .map(ListedHandRule::rule)
                .collect(Collectors.toUnmodifiableSet());
    }

    public void remove(UUID id) {
        jdbc.update("delete from pack_hand_rules where id = ?", id);
    }

    /** Removes the rule unless a maintainer has confirmed it, also while this call waits for that confirmation. */
    public void removeUnconfirmed(UUID id) {
        jdbc.update("delete from pack_hand_rules where id = ? and confirmed_at is null", id);
    }

    public void clear(String language) {
        jdbc.update("delete from pack_hand_rules where language_code = ?", language);
    }

    /** Records the first confirmation of a rule. False when there is no such rule. */
    public boolean confirm(UUID id, UUID maintainer) {
        int first = jdbc.update("""
                update pack_hand_rules set confirmed_by = ?, confirmed_at = now()
                where id = ? and confirmed_at is null
                """, maintainer, id);
        return first == 1
                || Boolean.TRUE.equals(jdbc.queryForObject(
                        "select exists (select 1 from pack_hand_rules where id = ?)", Boolean.class, id));
    }

    private static ListedHandRule toListed(ResultSet rs, int row) throws SQLException {
        return new ListedHandRule(rs.getObject("id", UUID.class), rs.getString("language_code"), toRule(rs));
    }

    private static HandRule toRule(ResultSet rs) throws SQLException {
        String key = rs.getString("key");
        Array sounds = rs.getArray("sounds");
        return sounds == null
                ? new HandRule.Phoneme(
                        key, SoundClass.valueOf(rs.getString("sound_class").toUpperCase(Locale.ROOT)))
                : new HandRule.Letters(key, List.of((String[]) Objects.requireNonNull(sounds.getArray())));
    }
}
