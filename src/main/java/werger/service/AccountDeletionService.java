package werger.service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.User;
import werger.ports.Result;

/**
 * Purges a user's personal details and returns their unfinished work to the queue, leaving approved contributions and
 * their points attributed to the retained account row.
 *
 * <p>A SHA-256 hash of the sign-in subject and the time of the deletion are kept too, with no link to that row.
 * {@link SignInService} needs the hash to refuse the subject from then on. After the commit, the sign-in record is
 * deleted at the provider.
 */
public class AccountDeletionService {
    private final UserRepo users;
    private final WorkItemRepo workItems;
    private final TransactionTemplate transactions;
    private final PackEntryRepo entries;
    private final Consumer<String> changed;
    private final Predicate<String> removeSignIn;

    /**
     * After a deletion has committed, {@code removeSignIn} takes the subject and says whether its record is gone.
     * {@code changed} then hears each language the person has pack entries in: an open pull request may still name
     * them.
     */
    public AccountDeletionService(
            UserRepo users,
            WorkItemRepo workItems,
            TransactionTemplate transactions,
            PackEntryRepo entries,
            Consumer<String> changed,
            Predicate<String> removeSignIn) {
        this.users = users;
        this.workItems = workItems;
        this.transactions = transactions;
        this.entries = entries;
        this.changed = changed;
        this.removeSignIn = removeSignIn;
    }

    /**
     * Deletes the account of {@code user}. The subject is taken from the argument, because the purge clears it in the
     * row, and so may a concurrent deletion.
     */
    public Result<DeletionError, SignInRecordState> delete(User user) {
        Result<DeletionError, List<String>> purged =
                Objects.requireNonNull(transactions.execute(status -> purge(status, user.id())));
        return purged.fold(Result::err, languages -> finished(user.authProviderRef(), languages));
    }

    private Result<DeletionError, SignInRecordState> finished(String subject, List<String> languages) {
        boolean gone = removeSignIn.test(subject);
        languages.forEach(changed);
        return Result.ok(gone ? SignInRecordState.REMOVED : SignInRecordState.PENDING);
    }

    /** Purges the person and frees their unfinished work. Returns the languages of their pack entries. */
    private Result<DeletionError, List<String>> purge(TransactionStatus status, UUID userId) {
        if (!users.purge(userId)) {
            status.setRollbackOnly();
            return Result.err(new DeletionError.UnknownUser());
        }
        workItems.releaseUnfinishedWorkOf(userId);
        return Result.ok(entries.languagesOf(userId));
    }
}
