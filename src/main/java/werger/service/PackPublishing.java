package werger.service;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * Publishes a language's pack in the background, so that the caller never waits and never sees a failure. Runs do not
 * overlap, and a request made during a run leads to a later one.
 */
public class PackPublishing implements Consumer<String>, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PackPublishing.class);

    private final Function<String, Result<SourceError, PackPublication>> publish;
    private final ExecutorService worker =
            Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final Set<String> waiting = ConcurrentHashMap.newKeySet();

    public PackPublishing(Function<String, Result<SourceError, PackPublication>> publish) {
        this.publish = publish;
    }

    /** Asks {@code publishing} for a run for each language of {@code waiting}, on a thread of its own. */
    public static Thread catchUp(Supplier<List<String>> waiting, Consumer<String> publishing) {
        return Thread.ofVirtual().start(() -> {
            try {
                waiting.get().forEach(publishing);
            } catch (RuntimeException e) {
                LOG.warn(
                        "Languages waiting for a pack could not be read: {}",
                        e.getClass().getName());
            }
        });
    }

    /** Asks for a run for {@code language}. */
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
            // The other server may have read the entries before the one that asked for this run.
            if (result.equals(Result.ok(new PackPublication.Busy()))) {
                accept(language);
            }
        } catch (RuntimeException e) {
            // The message can hold a row's values, so only the type is logged.
            LOG.warn(
                    "Publishing the pack of {} failed: {}",
                    language,
                    e.getClass().getName());
        }
    }

    private static void log(String language, Result<SourceError, PackPublication> result) {
        switch (result) {
            case Result.Err<SourceError, PackPublication>(SourceError error) ->
                LOG.warn("Publishing the pack of {} failed: {}", language, error);
            case Result.Ok<SourceError, PackPublication>(PackPublication.Foreign(String file)) ->
                LOG.warn("Pack of {} not published: {} holds what Werger did not write", language, file);
            case Result.Ok<SourceError, PackPublication>(PackPublication outcome) ->
                LOG.info("Pack of {}: {}", language, outcome);
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
