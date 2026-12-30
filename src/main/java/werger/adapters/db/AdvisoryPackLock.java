package werger.adapters.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessResourceFailureException;
import werger.ports.PackLock;

/**
 * A Postgres advisory lock per language, scoped to a transaction because the transaction pooler does not keep a session.
 * The transaction has a connection of its own, outside Spring's, so what the work stores commits on its own.
 */
public class AdvisoryPackLock implements PackLock {
    // Keeps these keys apart from any other advisory lock in the database.
    private static final String NAMESPACE = "werger.pack";
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final DataSource pool;
    private final Duration wait;

    /**
     * Locks over {@code pool}, which also serves the work's own queries.
     *
     * @param pool the database pool
     * @param wait how long to wait for a taken lock, more than zero
     */
    public AdvisoryPackLock(DataSource pool, Duration wait) {
        this.pool = pool;
        this.wait = wait;
    }

    @Override
    public <T> Optional<T> holding(String language, Supplier<T> work) {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try {
                return take(connection, language) ? Optional.of(work.get()) : Optional.empty();
            } finally {
                // Nothing is written here; the end of the transaction releases the lock.
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("the publish lock failed", e);
        }
    }

    private boolean take(Connection connection, String language) throws SQLException {
        try (PreparedStatement timeout = connection.prepareStatement("select set_config('lock_timeout', ?, true)");
                PreparedStatement lock =
                        connection.prepareStatement("select pg_advisory_xact_lock(hashtext(?), hashtext(?))")) {
            timeout.setString(1, wait.toMillis() + "ms");
            timeout.execute();
            lock.setString(1, NAMESPACE);
            lock.setString(2, language);
            lock.execute();
            return true;
        } catch (SQLException e) {
            if (LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
                return false;
            }
            throw e;
        }
    }
}
