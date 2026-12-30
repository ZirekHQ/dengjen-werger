package werger;

import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.SignInRemovalRepo;
import werger.ports.SignInRecords;
import werger.service.SignInRemoval;

/** Keeps the catch-up at start of every unit-test context away from the database: nothing waits there. */
@Configuration
class NoWaitingSignIns {
    @Bean
    @Primary
    SignInRemoval noWaitingSignInRemoval(SignInRecords records, JdbcTemplate jdbc) {
        return new SignInRemoval(records, new SignInRemovalRepo(jdbc) {
            @Override
            public List<String> subjects() {
                return List.of();
            }

            @Override
            public void remove(String subject) {
                // Nothing waits here, so there is no row to remove.
            }
        });
    }
}
