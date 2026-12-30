package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;

class AccountDeletionServiceTest {
    private final List<String> events = new ArrayList<>();
    private boolean known = true;
    private boolean readable = true;

    private final AccountDeletionService service = new AccountDeletionService(
            new UserRepo(new JdbcTemplate()) {
                @Override
                public boolean purge(UUID user) {
                    return known;
                }
            },
            new WorkItemRepo(new JdbcTemplate()) {
                @Override
                public int releaseUnfinishedWorkOf(UUID user) {
                    return 0;
                }
            },
            NoTransactions.recording(events),
            new PackEntryRepo(new JdbcTemplate()) {
                @Override
                public List<String> languagesOf(UUID user) {
                    if (!readable) {
                        throw new QueryTimeoutException("the languages cannot be read");
                    }
                    return List.of("kmr", "zxx");
                }
            },
            events::add);

    @Test
    void a_deletion_asks_for_a_pack_run_in_each_language_after_it_commits() {
        service.delete(UUID.randomUUID());

        assertThat(events).containsExactly("begin", "commit", "kmr", "zxx");
    }

    @Test
    void a_deletion_whose_languages_cannot_be_read_is_rolled_back() {
        readable = false;
        UUID user = UUID.randomUUID();

        assertThatThrownBy(() -> service.delete(user)).isInstanceOf(QueryTimeoutException.class);

        assertThat(events).containsExactly("begin", "rollback");
    }

    @Test
    void deleting_an_unknown_account_asks_for_no_run() {
        known = false;

        service.delete(UUID.randomUUID());

        assertThat(events).doesNotContain("kmr", "zxx");
    }
}
