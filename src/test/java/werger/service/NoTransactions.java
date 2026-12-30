package werger.service;

import java.util.ArrayList;
import java.util.List;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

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

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
        events.add("begin");
        return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) {
        events.add("commit");
    }

    @Override
    public void rollback(TransactionStatus status) {
        events.add("rollback");
    }
}
