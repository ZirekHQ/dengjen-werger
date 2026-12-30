package werger.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * Publishes a language's pack in the background, so that the caller never waits and never sees a failure. Runs do not
 * overlap, and a request made during a run leads to a later one. A run that ends in a transient error or an exception
 * is asked for again, after a delay that doubles with each further failure of the language up to an hour.
 */
public class PackPublishing implements Consumer<String>, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PackPublishing.class);
    private static final Duration FIRST_DELAY = Duration.ofSeconds(30);
    private static final Duration LONGEST_DELAY = Duration.ofHours(1);
    // Enough doublings to pass the longest delay, and few enough not to overflow.
    private static final int DOUBLINGS = 7;

    private final Function<String, Result<SourceError, PackPublication>> publish;
    private final BiConsumer<Duration, Runnable> later;
    private final ExecutorService worker =
            Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final Set<String> waiting = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> retrying = new ConcurrentHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();

    public PackPublishing(Function<String, Result<SourceError, PackPublication>> publish) {
        this(publish, PackPublishing::afterDelay);
    }

    PackPublishing(
            Function<String, Result<SourceError, PackPublication>> publish, BiConsumer<Duration, Runnable> later) {
        this.publish = publish;
        this.later = later;
    }

    private static void afterDelay(Duration delay, Runnable task) {
        CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                .execute(task);
    }

    /** Asks for a run for each language of {@code languages}, on a thread of its own, until they can be read. */
    public Thread catchUp(Supplier<List<String>> languages) {
        return Thread.ofVirtual().start(() -> sweep(languages, 1));
    }

    private void sweep(Supplier<List<String>> languages, int attempt) {
        if (worker.isShutdown()) {
            return;
        }
        try {
            languages.get().forEach(this);
        } catch (RuntimeException e) {
            LOG.warn(
                    "Languages waiting for a pack could not be read: {}",
                    e.getClass().getName());
            later.accept(delay(attempt), () -> sweep(languages, attempt + 1));
        }
    }

    @Override
    public void accept(String language) {
        if (waiting.add(language)) {
            try {
                worker.execute(() -> run(language));
            } catch (RejectedExecutionException _) {
                LOG.info("Pack of {} not published: shutting down", language);
            }
        }
    }

    private void run(String language) {
        // Removed before the run reads, so a later request is not taken as covered by it.
        waiting.remove(language);
        try {
            Result<SourceError, PackPublication> result = publish.apply(language);
            log(language, result);
            follow(language, result);
        } catch (RuntimeException e) {
            // The message can hold a row's values, so only the type is logged.
            LOG.warn(
                    "Publishing the pack of {} failed: {}",
                    language,
                    e.getClass().getName());
            retry(language);
        }
    }

    private void follow(String language, Result<SourceError, PackPublication> result) {
        switch (result) {
            case Result.Err<SourceError, PackPublication>(SourceError error) when mayPass(error) -> retry(language);
            // The other server may have read the entries before the one that asked for this run.
            case Result.Ok<SourceError, PackPublication>(PackPublication.Busy()) -> accept(language);
            default -> {
                failures.remove(language);
                retrying.remove(language);
            }
        }
    }

    private static boolean mayPass(SourceError error) {
        return switch (error) {
            case SourceError.Transient _ -> true;
            case SourceError.Rejected _ -> false;
        };
    }

    /** One retry waits for a language at a time, however many of its runs fail. */
    private void retry(String language) {
        int failed = failures.merge(language, 1, Integer::sum);
        Object retry = new Object();
        if (retrying.putIfAbsent(language, retry) == null) {
            later.accept(delay(failed), () -> {
                // A success since this one was scheduled has cancelled it.
                if (retrying.remove(language, retry)) {
                    accept(language);
                }
            });
        }
    }

    private static Duration delay(int failed) {
        Duration doubled = FIRST_DELAY.multipliedBy(1L << Math.min(failed - 1, DOUBLINGS));
        return doubled.compareTo(LONGEST_DELAY) < 0 ? doubled : LONGEST_DELAY;
    }

    private static void log(String language, Result<SourceError, PackPublication> result) {
        switch (result) {
            case Result.Err<SourceError, PackPublication>(SourceError error) ->
                LOG.warn("Publishing the pack of {} failed: {}", language, error);
            case Result.Ok<SourceError, PackPublication>(PackPublication.Foreign(String file)) ->
                LOG.warn("Pack of {} not published: {} holds what Werger did not write", language, file);
            case Result.Ok<SourceError, PackPublication>(PackPublication.NoSpelling()) ->
                LOG.warn(
                        "Pack of {} not proposed: it has no spelling. Any rejected entry on main stays on main until a"
                                + " spelling is accepted",
                        language);
            case Result.Ok<SourceError, PackPublication>(PackPublication outcome) ->
                LOG.info("Pack of {}: {}", language, outcome);
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
