package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class AccountDeletionServiceTest {
    private static final User USER = new User(
            UUID.randomUUID(),
            "subject-1",
            Role.CONTRIBUTOR,
            UserStatus.ACTIVE,
            ZoneId.of("UTC"),
            Optional.empty(),
            Optional.empty(),
            false);

    private final List<String> events = new ArrayList<>();
    private final List<String> writes = new ArrayList<>();
    private boolean known = true;
    private boolean readable = true;
    private boolean recordGone = true;
    private boolean announceable = true;

    private final AccountDeletionService service = new AccountDeletionService(
            new UserRepo(new JdbcTemplate()) {
                @Override
                public boolean purge(UUID user) {
                    writes.add("purge " + user);
                    return known;
                }
            },
            new WorkItemRepo(new JdbcTemplate()) {
                @Override
                public int releaseUnfinishedWorkOf(UUID user) {
                    writes.add("release " + user);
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
            language -> {
                if (!announceable) {
                    throw new IllegalStateException("no pack run can be asked for");
                }
                events.add(language);
            },
            subject -> {
                events.add("remove " + subject);
                return recordGone;
            });

    @Test
    void a_deletion_purges_the_account_and_releases_its_unfinished_work() {
        service.delete(USER);

        assertThat(writes).containsExactly("purge " + USER.id(), "release " + USER.id());
    }

    @Test
    void deleting_an_unknown_account_reports_it_and_releases_nothing() {
        known = false;

        assertThat(service.delete(USER)).isEqualTo(Result.err(new DeletionError.UnknownUser()));

        assertThat(writes).containsExactly("purge " + USER.id());
    }

    @Test
    void a_deletion_asks_for_pack_runs_and_removes_the_sign_in_record_after_it_commits() {
        assertThat(service.delete(USER)).isEqualTo(Result.ok(SignInRecordState.REMOVED));

        assertThat(events).containsExactly("begin", "commit", "remove subject-1", "kmr", "zxx");
    }

    @Test
    void the_sign_in_record_is_removed_even_when_no_pack_run_can_be_asked_for() {
        announceable = false;

        assertThatThrownBy(() -> service.delete(USER)).isInstanceOf(IllegalStateException.class);

        assertThat(events).containsExactly("begin", "commit", "remove subject-1");
    }

    @Test
    void a_record_that_is_not_removed_is_reported_as_pending() {
        recordGone = false;

        assertThat(service.delete(USER)).isEqualTo(Result.ok(SignInRecordState.PENDING));
    }

    @Test
    void a_deletion_whose_languages_cannot_be_read_is_rolled_back() {
        readable = false;

        assertThatThrownBy(() -> service.delete(USER)).isInstanceOf(QueryTimeoutException.class);

        assertThat(events).containsExactly("begin", "rollback");
    }

    @Test
    void deleting_an_unknown_account_asks_for_no_run_and_no_removal() {
        known = false;

        service.delete(USER);

        assertThat(events).containsExactly("begin", "rollback");
    }
}
