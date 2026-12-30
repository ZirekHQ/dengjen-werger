package werger.service;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.ports.Result;

/**
 * Purges a user's personal details and returns their unfinished work to the queue, leaving approved contributions and
 * their points attributed to the retained account row.
 *
 * <p>A SHA-256 hash of the sign-in subject and the time of the deletion are kept too, with no link to that row.
 * {@link SignInService} needs them to refuse tokens from before the deletion.
 */
public class AccountDeletionService {
    private final UserRepo users;
    private final WorkItemRepo workItems;
    private final TransactionTemplate transactions;
    private final PackEntryRepo entries;
    private final Consumer<String> changed;

    /**
     * {@code changed} hears, after a deletion has committed, each language the person has pack entries in: an open pull
     * request may still name them.
     */
    public AccountDeletionService(
            UserRepo users,
            WorkItemRepo workItems,
            TransactionTemplate transactions,
            PackEntryRepo entries,
            Consumer<String> changed) {
        this.users = users;
        this.workItems = workItems;
        this.transactions = transactions;
        this.entries = entries;
        this.changed = changed;
    }

    public Result<DeletionError, Void> delete(UUID userId) {
        Result<DeletionError, Void> result =
                Objects.requireNonNull(transactions.execute(status -> purge(status, userId)));
        return result.fold(error -> result, done -> announced(userId, result));
    }

    private Result<DeletionError, Void> announced(UUID userId, Result<DeletionError, Void> result) {
        entries.languagesOf(userId).forEach(changed);
        return result;
    }

    private Result<DeletionError, Void> purge(TransactionStatus status, UUID userId) {
        if (!users.purge(userId)) {
            status.setRollbackOnly();
            return Result.err(new DeletionError.UnknownUser());
        }
        workItems.releaseUnfinishedWorkOf(userId);
        return Result.ok(null);
    }
}
