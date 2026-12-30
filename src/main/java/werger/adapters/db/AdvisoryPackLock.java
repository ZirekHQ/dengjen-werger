package werger.adapters.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import werger.ports.PackLock;

/**
 * A Postgres advisory lock per language, scoped to a transaction because the transaction pooler does not keep a session.
 * The transaction has a connection of its own, outside Spring's, so what the work stores commits on its own.
 */
public class AdvisoryPackLock implements PackLock {
    // Hashed into the first of the lock's two keys; the language's hash is the second. Two languages can therefore
    // share
    // a key, and then they only wait for each other.
    private static final String NAMESPACE = "werger.pack";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final int CHECK_SECONDS = 10;
    private static final Logger LOG = LoggerFactory.getLogger(AdvisoryPackLock.class);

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
    public <T> Optional<T> holding(String language, Function<BooleanSupplier, T> work) {
        Connection connection = connect();
        try {
            connection.setAutoCommit(false);
            return take(connection, language) ? Optional.of(work.apply(() -> held(connection))) : Optional.empty();
        } catch (SQLException e) {
            throw failed(e);
        } finally {
            release(connection);
        }
    }

    private Connection connect() {
        try {
            return pool.getConnection();
        } catch (SQLException e) {
            throw failed(e);
        }
    }

    private static DataAccessResourceFailureException failed(SQLException cause) {
        return new DataAccessResourceFailureException("the publish lock failed", cause);
    }

    // Nothing is written here; the end of the transaction releases the lock. A transaction that is already gone must
    // not hide what the work answered, or why it failed.
    private static void release(Connection connection) {
        try (connection) {
            connection.rollback();
        } catch (SQLException e) {
            LOG.warn("Releasing the publish lock failed: SQLSTATE {}", e.getSQLState());
        }
    }

    // This transaction takes no other advisory lock, so any it holds is the language's.
    private static boolean held(Connection connection) {
        String query = "select exists (select 1 from pg_locks where locktype = 'advisory' and pid = pg_backend_pid())";
        try (PreparedStatement lock = connection.prepareStatement(query)) {
            lock.setQueryTimeout(CHECK_SECONDS);
            try (ResultSet found = lock.executeQuery()) {
                return found.next() && found.getBoolean(1);
            }
        } catch (SQLException e) {
            LOG.warn("The publish lock was lost: SQLSTATE {}", e.getSQLState());
            return false;
        }
    }

    private boolean take(Connection connection, String language) throws SQLException {
        // A run can wait on GitHub for longer than a server lets a transaction stay idle.
        String settings = "select set_config('lock_timeout', ?, true),"
                + " set_config('idle_in_transaction_session_timeout', '0', true)";
        try (PreparedStatement timeout = connection.prepareStatement(settings);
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
