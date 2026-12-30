package werger.adapters.db;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** The sign-in records still to delete. {@link UserRepo#purge} is meant to add them. */
public class SignInRemovalRepo {
    private final JdbcTemplate jdbc;

    public SignInRemovalRepo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The subjects waiting, oldest first. */
    public List<String> subjects() {
        return jdbc.queryForList("select subject from sign_in_removals order by requested_at", String.class);
    }

    public void remove(String subject) {
        jdbc.update("delete from sign_in_removals where subject = ?", subject);
    }
}
