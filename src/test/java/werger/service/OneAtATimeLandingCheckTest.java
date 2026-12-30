package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OneAtATimeLandingCheckTest {
    private static final Duration LONG = Duration.ofSeconds(10);

    private final CountDownLatch inside = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger entered = new AtomicInteger();

    private final LandingCheck held = language -> {
        entered.incrementAndGet();
        inside.countDown();
        return await(release);
    };

    @Test
    void a_second_check_waits_until_the_first_has_ended() throws Exception {
        var check = new OneAtATimeLandingCheck(held, LONG);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> check.recordLanded("kmr"));
            await(inside);
            var second = new Thread(() -> check.recordLanded("zza"));
            second.start();
            waitUntilParked(second);

            assertThat(entered).hasValue(1);
            release.countDown();

            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            second.join(LONG);
            assertThat(entered).hasValue(2);
        }
    }

    @Test
    void a_check_gives_up_after_the_bound() throws Exception {
        var check = new OneAtATimeLandingCheck(held, Duration.ofMillis(50));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> check.recordLanded("kmr"));
            await(inside);

            var second = executor.submit(() -> check.recordLanded("kmr"));
            try {
                assertThat(second.get(5, TimeUnit.SECONDS)).isFalse();
                assertThat(entered).hasValue(1);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void an_interrupted_waiter_gives_up_and_stays_interrupted() {
        var check = new OneAtATimeLandingCheck(language -> true, LONG);
        Thread.currentThread().interrupt();

        boolean checked = check.recordLanded("kmr");

        assertThat(Thread.interrupted()).isTrue();
        assertThat(checked).isFalse();
    }

    @Test
    void a_check_that_throws_gives_up_its_turn() {
        var check = new OneAtATimeLandingCheck(
                language -> {
                    if (entered.incrementAndGet() == 1) {
                        throw new IllegalStateException("broken");
                    }
                    return true;
                },
                Duration.ofMillis(50));

        assertThatIllegalStateException().isThrownBy(() -> check.recordLanded("kmr"));

        assertThat(check.recordLanded("kmr")).isTrue();
    }

    private static void waitUntilParked(Thread thread) {
        long deadline = System.nanoTime() + LONG.toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
