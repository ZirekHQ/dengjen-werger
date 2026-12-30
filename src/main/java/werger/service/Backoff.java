package werger.service;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The wait before trying failed background work again: it doubles with each failure, up to an hour. */
final class Backoff {
    private static final Duration FIRST_DELAY = Duration.ofSeconds(30);
    private static final Duration LONGEST_DELAY = Duration.ofHours(1);
    // Enough doublings to pass the longest delay, and few enough not to overflow.
    private static final int DOUBLINGS = 7;

    private Backoff() {}

    static Duration delay(int failed) {
        Duration doubled = FIRST_DELAY.multipliedBy(1L << Math.min(failed - 1, DOUBLINGS));
        return doubled.compareTo(LONGEST_DELAY) < 0 ? doubled : LONGEST_DELAY;
    }

    static void afterDelay(Duration delay, Runnable task) {
        CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                .execute(task);
    }
}
