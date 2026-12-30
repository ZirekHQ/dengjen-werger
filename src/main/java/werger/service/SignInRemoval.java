package werger.service;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import werger.adapters.db.SignInRemovalRepo;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/**
 * Deletes waiting sign-in records at the provider, and tries again in the background until each is gone. Another server
 * may try the same record at the same time, because a record that is already gone counts as deleted.
 */
public class SignInRemoval implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SignInRemoval.class);

    private final SignInRecords records;
    private final SignInRemovalRepo pending;
    private final BiConsumer<Duration, Runnable> later;
    private final Set<String> retrying = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public SignInRemoval(SignInRecords records, SignInRemovalRepo pending) {
        this(records, pending, Backoff::afterDelay);
    }

    SignInRemoval(SignInRecords records, SignInRemovalRepo pending, BiConsumer<Duration, Runnable> later) {
        this.records = records;
        this.pending = pending;
        this.later = later;
    }

    /**
     * Tries once on the caller's thread. Call it outside a transaction, after the row for {@code subject} is committed.
     *
     * @return whether the record is gone at the provider. A record that stays, or a row that cannot be removed, is
     *     tried again later.
     */
    public boolean remove(String subject) {
        boolean gone = attempt(subject);
        if (!(gone && forgotten(subject)) && retrying.add(subject)) {
            schedule(subject, 1);
        }
        return gone;
    }

    /**
     * Tries every waiting record, on a thread of its own. Reading the list is retried until it succeeds; each record
     * then retries on its own schedule.
     */
    public Thread catchUp() {
        return Thread.ofVirtual().start(() -> sweep(1));
    }

    private void sweep(int failed) {
        try {
            pending.subjects().forEach(this::remove);
        } catch (RuntimeException e) {
            LOG.warn(
                    "Waiting sign-in records could not be read: {}",
                    e.getClass().getName());
            later(failed, () -> sweep(failed + 1));
        }
    }

    private void schedule(String subject, int failed) {
        later(failed, () -> {
            if (attempt(subject) && forgotten(subject)) {
                retrying.remove(subject);
            } else {
                schedule(subject, failed + 1);
            }
        });
    }

    private void later(int failed, Runnable task) {
        if (!closed) {
            later.accept(Backoff.delay(failed), () -> {
                if (!closed) {
                    task.run();
                }
            });
        }
    }

    private boolean attempt(String subject) {
        try {
            return records.delete(subject).fold(this::kept, _ -> true);
        } catch (RuntimeException e) {
            // The message can hold the subject, so only the type is logged.
            LOG.warn("Deleting a sign-in record failed: {}", e.getClass().getName());
            return false;
        }
    }

    private boolean forgotten(String subject) {
        try {
            pending.remove(subject);
            return true;
        } catch (RuntimeException e) {
            LOG.warn(
                    "The row of a deleted sign-in record is not cleaned up yet: {}",
                    e.getClass().getName());
            return false;
        }
    }

    private boolean kept(SignInRecordError error) {
        switch (error) {
            case SignInRecordError.Refused(int status) ->
                LOG.error("Supabase refused the secret key with status {}; a sign-in record stays", status);
            case SignInRecordError.Unavailable(String cause) ->
                LOG.warn("A sign-in record is not deleted yet: {}", cause);
        }
        return false;
    }

    @Override
    public void close() {
        closed = true;
    }
}
