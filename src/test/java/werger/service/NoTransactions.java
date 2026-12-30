package werger.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.UserRepo;

/** Runs transactional callbacks with no database, for service tests whose repos are stubs. */
final class NoTransactions implements PlatformTransactionManager {
    private final List<String> events;

    private NoTransactions(List<String> events) {
        this.events = events;
    }

    static TransactionTemplate template() {
        return recording(new ArrayList<>());
    }

    /** Notes each begin, commit and rollback in {@code events}. */
    static TransactionTemplate recording(List<String> events) {
        return new TransactionTemplate(new NoTransactions(events));
    }

    /** A guard over no database, to which every account still exists. */
    static AccountGuard accounts() {
        return accounts(template());
    }

    static AccountGuard accounts(TransactionTemplate transactions) {
        return guard(transactions, false);
    }

    /** A guard to which the account that saves is deleted. */
    static AccountGuard deletedAccounts() {
        return guard(template(), true);
    }

    private static AccountGuard guard(TransactionTemplate transactions, boolean deleted) {
        UserRepo users = new UserRepo(new JdbcTemplate()) {
            @Override
            public boolean lockUnlessDeleted(UUID actor, UUID other) {
                return !deleted;
            }
        };
        return new AccountGuard(users, transactions);
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
        events.add("begin");
        return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) {
        // A real manager rolls back here what the callback marked.
        events.add(status.isRollbackOnly() ? "rollback" : "commit");
    }

    @Override
    public void rollback(TransactionStatus status) {
        events.add("rollback");
    }
}
