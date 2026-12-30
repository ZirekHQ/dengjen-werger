package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import werger.ports.Result;

class AccountGuardTest {
    private static final UUID ACTOR = UUID.randomUUID();

    private final List<String> events = new ArrayList<>();
    private final AccountGuard accounts = NoTransactions.accounts(NoTransactions.recording(events));

    @Test
    void aSaveOfAnExistingAccountRunsAndCommits() {
        assertThat(accounts.save(ACTOR, "deleted", () -> Result.ok("saved"))).isEqualTo(Result.ok("saved"));
        assertThat(events).containsExactly("begin", "commit");
    }

    @Test
    void aRefusedSaveRollsBack() {
        assertThat(accounts.save(ACTOR, "deleted", () -> Result.err("taken"))).isEqualTo(Result.err("taken"));
        assertThat(events).containsExactly("begin", "rollback");
    }

    @Test
    void aSaveOfADeletedAccountNeverRuns() {
        Result<String, String> result = NoTransactions.deletedAccounts().save(ACTOR, "deleted", () -> {
            throw new AssertionError("the save ran");
        });

        assertThat(result).isEqualTo(Result.err("deleted"));
    }
}
