package werger.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.UserRepo;
import werger.domain.User;
import werger.ports.Result;

/**
 * Matches a verified sign-in to its account, creating the account on the first sign-in. A sign-in from before the
 * subject deleted an account is refused, so a token that is still valid cannot bring the account back.
 */
public class SignInService {
    /** Token times have whole seconds, and the sign-in provider's clock may run ahead of the database's. */
    private static final Duration CLOCK_TOLERANCE = Duration.ofSeconds(1);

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
     * @param signedInAt when the person signed in; empty is refused once the subject has deleted an account
     * @return the existing or newly created user, or why there is none
     */
    public Result<SignInError, User> signIn(String subject, Optional<Instant> signedInAt) {
        Optional<User> known = users.findByAuthProviderRef(subject);
        return known.isPresent()
                ? admit(known, subject, signedInAt)
                : Objects.requireNonNull(transactions.execute(status -> provision(status, subject, signedInAt)));
    }

    private Result<SignInError, User> provision(
            TransactionStatus status, String subject, Optional<Instant> signedInAt) {
        users.provision(subject);
        Result<SignInError, User> result = admit(users.findByAuthProviderRef(subject), subject, signedInAt);
        if (result instanceof Result.Err) {
            status.setRollbackOnly();
        }
        return result;
    }

    // The deletion is read last: the insert may have waited for it to commit, and an earlier read would miss it.
    private Result<SignInError, User> admit(Optional<User> found, String subject, Optional<Instant> signedInAt) {
        Optional<Instant> deletion = users.findDeletion(subject);
        if (found.isEmpty() && deletion.isEmpty()) {
            throw new IllegalStateException("No account after provisioning, and no deletion is recorded");
        }
        return found.filter(_ -> !predates(deletion, signedInAt))
                .<Result<SignInError, User>>map(Result::ok)
                .orElseGet(() -> Result.err(new SignInError.SignedInBeforeDeletion()));
    }

    private static boolean predates(Optional<Instant> deletion, Optional<Instant> signedInAt) {
        return deletion.map(deletedAt -> deletedAt.plus(CLOCK_TOLERANCE))
                .filter(limit -> signedInAt.filter(limit::isBefore).isEmpty())
                .isPresent();
    }
}
