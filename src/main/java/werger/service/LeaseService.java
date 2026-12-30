package werger.service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import werger.adapters.db.WorkItemRepo;
import werger.domain.WorkItem;
import werger.ports.Result;

/** Leases the first candidate the caller wins; the database, not this class, decides who wins a contested item. */
public class LeaseService {
    static final Duration LEASE_WINDOW = Duration.ofMinutes(30);

    private final WorkItemRepo repo;
    private final AccountGuard accounts;
    private final Clock clock;

    public LeaseService(WorkItemRepo repo, AccountGuard accounts, Clock clock) {
        this.repo = repo;
        this.accounts = accounts;
        this.clock = clock;
    }

    /**
     * Takes an already-fetched candidate list so leasing for translation and dispatch for review can share one FIFO
     * selection query instead of two.
     */
    public Result<LeaseError, Optional<WorkItem>> leaseNext(List<WorkItem> candidates, UUID userId) {
        // Lazy stream: stops at the first win or refusal, so only the attempts up to it touch the database.
        return candidates.stream()
                .map(candidate -> attempt(candidate, userId))
                .filter(result -> !result.equals(Result.ok(Optional.empty())))
                .findFirst()
                .orElseGet(() -> Result.ok(Optional.empty()));
    }

    // One transaction for each candidate, so that a lost attempt keeps no lock while the next one runs.
    private Result<LeaseError, Optional<WorkItem>> attempt(WorkItem candidate, UUID userId) {
        return accounts.save(userId, new LeaseError.AccountDeleted(), () -> {
            boolean won = repo.tryLease(candidate.id(), userId, clock.instant().plus(LEASE_WINDOW));
            return Result.ok(won ? Optional.of(candidate) : Optional.empty());
        });
    }
}
