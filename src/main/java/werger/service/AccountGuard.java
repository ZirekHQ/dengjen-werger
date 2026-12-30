package werger.service;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.UserRepo;
import werger.ports.Result;

/**
 * Runs a volunteer's save in one transaction that no account deletion can cross: a deletion waits for the save, and a
 * save that waited for a deletion is refused. Every save of a volunteer goes through here.
 */
public class AccountGuard {
    private final UserRepo users;
    private final TransactionTemplate transactions;

    public AccountGuard(UserRepo users, TransactionTemplate transactions) {
        this.users = users;
        this.transactions = transactions;
    }

    /**
     * Runs {@code work} unless the account of {@code actor} is deleted, in which case the answer is {@code deleted}. An
     * error rolls the transaction back.
     */
    public <E, T> Result<E, T> save(UUID actor, E deleted, Supplier<Result<E, T>> work) {
        return save(actor, actor, deleted, work);
    }

    /**
     * Like {@link #save(UUID, Object, Supplier)}, for a {@code work} that also writes for {@code other}. A deletion of
     * {@code other} waits too, but a deleted {@code other} does not refuse the save.
     */
    public <E, T> Result<E, T> save(UUID actor, UUID other, E deleted, Supplier<Result<E, T>> work) {
        return Objects.requireNonNull(transactions.execute(status -> {
            // The account locks come before any other row lock, as in a deletion, so that the two cannot deadlock.
            Result<E, T> result = users.lockUnlessDeleted(actor, other) ? work.get() : Result.err(deleted);
            if (result instanceof Result.Err<E, T>) {
                status.setRollbackOnly();
            }
            return result;
        }));
    }
}
