package werger.service;

import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.UserRepo;
import werger.domain.User;
import werger.ports.Result;

/**
 * Matches a verified sign-in to its account, creating the account on the first sign-in. A subject that has deleted an
 * account is always refused: its sign-in record may still be waiting for deletion, which would take a new account's
 * sign-in with it.
 */
public class SignInService {
    private final UserRepo users;
    private final TransactionTemplate transactions;

    public SignInService(UserRepo users, TransactionTemplate transactions) {
        this.users = users;
        this.transactions = transactions;
    }

    /**
     * The account of this subject.
     *
     * @param subject the sign-in provider's stable subject
     * @return the existing or newly created user, or why there is none
     */
    public Result<SignInError, User> signIn(String subject) {
        Optional<User> known = users.findByAuthProviderRef(subject);
        return known.isPresent()
                ? admit(known, subject)
                : Objects.requireNonNull(transactions.execute(status -> provision(status, subject)));
    }

    private Result<SignInError, User> provision(TransactionStatus status, String subject) {
        users.provision(subject);
        Result<SignInError, User> result = admit(users.findByAuthProviderRef(subject), subject);
        if (result instanceof Result.Err) {
            status.setRollbackOnly();
        }
        return result;
    }

    // The deletion is read last: the insert may have waited for it to commit, and an earlier read would miss it.
    private Result<SignInError, User> admit(Optional<User> found, String subject) {
        boolean deleted = users.findDeletion(subject).isPresent();
        if (found.isEmpty() && !deleted) {
            throw new IllegalStateException("No account after provisioning, and no deletion is recorded");
        }
        return found.filter(_ -> !deleted)
                .<Result<SignInError, User>>map(Result::ok)
                .orElseGet(() -> Result.err(new SignInError.DeletedSubject()));
    }
}
