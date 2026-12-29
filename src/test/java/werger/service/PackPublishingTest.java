package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import werger.ports.Result;
import werger.ports.SourceError;

class PackPublishingTest {
    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void a_request_returns_at_once_and_runs_of_one_language_never_overlap() {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger running = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean();
        List<String> runs = new CopyOnWriteArrayList<>();
        try (PackPublishing publishing = new PackPublishing(language -> {
            overlapped.compareAndSet(false, running.incrementAndGet() > 1);
            runs.add(language);
            started.countDown();
            await(release);
            running.decrementAndGet();
            done.countDown();
            return Result.ok(new PackPublication.UpToDate());
        })) {
            publishing.accept("zxx");
            await(started);
            // Both arrive during the first run, so one later run covers them.
            publishing.accept("zxx");
            publishing.accept("zxx");
            release.countDown();
            await(done);
        }

        assertThat(runs).containsExactly("zxx", "zxx");
        assertThat(overlapped).isFalse();
    }

    @Test
    void a_failed_or_thrown_run_leaves_the_next_request_working() {
        CountDownLatch done = new CountDownLatch(3);
        AtomicInteger runs = new AtomicInteger();
        try (PackPublishing publishing = new PackPublishing(language -> {
            done.countDown();
            if (runs.incrementAndGet() == 1) {
                throw new IllegalStateException("broken");
            }
            return Result.err(new SourceError.Transient("down"));
        })) {
            publishing.accept("aaa");
            publishing.accept("bbb");
            publishing.accept("ccc");
            await(done);
        }

        assertThat(runs).hasValue(3);
    }

    @Test
    void a_request_after_shutdown_is_dropped_without_an_error() {
        AtomicInteger runs = new AtomicInteger();
        PackPublishing publishing = new PackPublishing(language -> {
            runs.incrementAndGet();
            return Result.ok(new PackPublication.UpToDate());
        });
        publishing.close();

        publishing.accept("zxx");

        assertThat(runs).hasValue(0);
    }
}
