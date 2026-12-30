package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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

    /** A scheduler that only records: a test runs each delayed task itself. */
    private static final class Later implements BiConsumer<Duration, Runnable> {
        private record Delayed(Duration delay, Runnable task) {}

        private final BlockingQueue<Delayed> asked = new LinkedBlockingQueue<>();

        @Override
        public void accept(Duration delay, Runnable task) {
            asked.add(new Delayed(delay, task));
        }

        Delayed next() {
            try {
                return Objects.requireNonNull(asked.poll(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static Result<SourceError, PackPublication> down() {
        return Result.err(new SourceError.Transient("down"));
    }

    @Test
    void a_failed_run_is_asked_for_again_after_a_delay_that_grows_up_to_an_hour_and_resets_after_a_success() {
        Later later = new Later();
        AtomicBoolean up = new AtomicBoolean();
        CountDownLatch succeeded = new CountDownLatch(1);
        List<Duration> delays = new ArrayList<>();
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    if (!up.get()) {
                        return down();
                    }
                    succeeded.countDown();
                    return Result.ok(new PackPublication.UpToDate());
                },
                later)) {
            publishing.accept("zxx");
            for (int failure = 1; failure <= 9; failure++) {
                Later.Delayed retry = later.next();
                delays.add(retry.delay());
                if (failure == 9) {
                    up.set(true);
                }
                retry.task().run();
            }
            await(succeeded);
            up.set(false);
            publishing.accept("zxx");
            delays.add(later.next().delay());
        }

        assertThat(delays)
                .containsExactly(
                        Duration.ofSeconds(30),
                        Duration.ofMinutes(1),
                        Duration.ofMinutes(2),
                        Duration.ofMinutes(4),
                        Duration.ofMinutes(8),
                        Duration.ofMinutes(16),
                        Duration.ofMinutes(32),
                        Duration.ofHours(1),
                        Duration.ofHours(1),
                        Duration.ofSeconds(30));
    }

    @Test
    void a_run_that_threw_is_asked_for_again() {
        Later later = new Later();
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger runs = new AtomicInteger();
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    int run = runs.incrementAndGet();
                    done.countDown();
                    if (run == 1) {
                        throw new IllegalStateException("broken");
                    }
                    return Result.ok(new PackPublication.UpToDate());
                },
                later)) {
            publishing.accept("zxx");
            later.next().task().run();
            await(done);
        }

        assertThat(runs).hasValue(2);
    }

    @Test
    void a_lasting_answer_is_not_asked_for_again() {
        Later later = new Later();
        Map<String, Result<SourceError, PackPublication>> answers = Map.of(
                "ref", Result.err(new SourceError.Rejected("no")),
                "for", Result.ok(new PackPublication.Foreign("language.toml")),
                "nos", Result.ok(new PackPublication.NoSpelling()),
                "upd", Result.ok(new PackPublication.UpToDate()),
                "end", down());
        BlockingQueue<String> runs = new LinkedBlockingQueue<>();
        List<String> ran = new ArrayList<>();
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    runs.add(language);
                    return answers.get(language);
                },
                later)) {
            List.of("ref", "for", "nos", "upd", "end").forEach(publishing);
            for (int run = 0; run < 5; run++) {
                ran.add(take(runs));
            }
            // Runs are serial, so the first retry asked for belongs to the first language that failed.
            later.next().task().run();
            ran.add(take(runs));
        }

        assertThat(ran).containsExactly("ref", "for", "nos", "upd", "end", "end");
    }

    private static String take(BlockingQueue<String> runs) {
        try {
            return Objects.requireNonNull(runs.poll(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void a_new_request_runs_at_once_and_adds_no_second_retry() {
        Later later = new Later();
        CountDownLatch done = new CountDownLatch(3);
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    done.countDown();
                    return down();
                },
                later)) {
            publishing.accept("zxx");
            later.next();
            publishing.accept("zxx");
            publishing.accept("yyy");
            later.next();
            await(done);
        }

        assertThat(later.asked).isEmpty();
    }

    @Test
    void a_retry_left_over_from_before_a_success_does_not_stand_in_for_the_next_one() {
        Later later = new Later();
        AtomicBoolean up = new AtomicBoolean();
        BlockingQueue<String> runs = new LinkedBlockingQueue<>();
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    // Read before the run shows itself, so the test cannot change the outcome under it.
                    boolean answers = up.get();
                    runs.add(language);
                    return answers ? Result.ok(new PackPublication.UpToDate()) : down();
                },
                later)) {
            publishing.accept("zxx");
            take(runs);
            Later.Delayed stale = later.next();
            up.set(true);
            publishing.accept("zxx");
            take(runs);
            up.set(false);
            publishing.accept("zxx");
            take(runs);

            assertThat(later.next().delay()).isEqualTo(Duration.ofSeconds(30));
            stale.task().run();
            publishing.accept("end");
            assertThat(take(runs)).isEqualTo("end");
        }
    }

    @Test
    void a_run_without_a_spelling_warns_that_rejected_entries_stay_on_main() {
        Logger log = (Logger) LoggerFactory.getLogger(PackPublishing.class);
        ListAppender<ILoggingEvent> heard = new ListAppender<>();
        heard.start();
        log.addAppender(heard);
        BlockingQueue<String> runs = new LinkedBlockingQueue<>();
        try (PackPublishing publishing = new PackPublishing(
                language -> {
                    runs.add(language);
                    return Result.ok(new PackPublication.NoSpelling());
                },
                new Later())) {
            publishing.accept("zxx");
            take(runs);
            // The one worker starts this run only after it has logged the one before.
            publishing.accept("end");
            take(runs);

            ILoggingEvent first = heard.list.getFirst();
            assertThat(first.getLevel()).isEqualTo(Level.WARN);
            assertThat(first.getFormattedMessage())
                    .contains("zxx", "rejected entry", "stays on main until a spelling is accepted");
        } finally {
            log.detachAppender(heard);
        }
    }

    @Test
    void a_retry_that_comes_due_after_shutdown_does_nothing() {
        Later later = new Later();
        AtomicInteger runs = new AtomicInteger();
        PackPublishing publishing = new PackPublishing(
                language -> {
                    runs.incrementAndGet();
                    return down();
                },
                later);
        publishing.accept("zxx");
        Later.Delayed retry = later.next();
        publishing.close();

        retry.task().run();

        assertThat(runs).hasValue(1);
        assertThat(later.asked).isEmpty();
    }

    @Test
    void a_catch_up_that_cannot_read_the_languages_reads_again_with_growing_delays_until_shutdown()
            throws InterruptedException {
        Later later = new Later();
        AtomicInteger reads = new AtomicInteger();
        PackPublishing publishing = new PackPublishing(language -> Result.ok(new PackPublication.UpToDate()), later);
        Thread catchUp = publishing.catchUp(() -> {
            reads.incrementAndGet();
            throw new IllegalStateException("no database");
        });
        assertThat(catchUp.join(Duration.ofSeconds(10))).isTrue();

        Later.Delayed first = later.next();
        first.task().run();
        Later.Delayed second = later.next();
        publishing.close();
        second.task().run();

        assertThat(List.of(first.delay(), second.delay()))
                .containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(1));
        assertThat(reads).hasValue(2);
        assertThat(later.asked).isEmpty();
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
            int run = runs.incrementAndGet();
            done.countDown();
            if (run == 1) {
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
    void catching_up_asks_for_each_waiting_language_without_making_the_caller_wait() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        List<String> asked = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(2);

        try (PackPublishing publishing = new PackPublishing(language -> {
            asked.add(language);
            done.countDown();
            return Result.ok(new PackPublication.UpToDate());
        })) {
            Thread catchUp = publishing.catchUp(() -> {
                await(release);
                return List.of("aaa", "bbb");
            });
            assertThat(asked).isEmpty();
            release.countDown();

            assertThat(catchUp.join(Duration.ofSeconds(10))).isTrue();
            await(done);
        }

        assertThat(asked).containsExactly("aaa", "bbb");
    }

    @Test
    void the_languages_are_swept_again_every_hour_until_shutdown() throws InterruptedException {
        Later later = new Later();
        BlockingQueue<String> ran = new LinkedBlockingQueue<>();
        AtomicInteger reads = new AtomicInteger();
        PackPublishing publishing = new PackPublishing(
                language -> {
                    ran.add(language);
                    return Result.ok(new PackPublication.UpToDate());
                },
                later);
        Thread catchUp = publishing.catchUp(() -> {
            reads.incrementAndGet();
            return List.of("zxx");
        });
        assertThat(catchUp.join(Duration.ofSeconds(10))).isTrue();
        assertThat(ran.poll(10, TimeUnit.SECONDS)).isEqualTo("zxx");

        Later.Delayed first = later.next();
        first.task().run();
        assertThat(ran.poll(10, TimeUnit.SECONDS)).isEqualTo("zxx");
        Later.Delayed second = later.next();
        publishing.close();
        second.task().run();

        assertThat(List.of(first.delay(), second.delay())).containsOnly(Duration.ofHours(1));
        assertThat(reads).hasValue(2);
        assertThat(later.asked).isEmpty();
    }

    @Test
    void an_hourly_sweep_that_cannot_read_the_languages_retries_and_then_waits_an_hour_again()
            throws InterruptedException {
        Later later = new Later();
        AtomicInteger reads = new AtomicInteger();
        try (PackPublishing publishing =
                new PackPublishing(language -> Result.ok(new PackPublication.UpToDate()), later)) {
            Thread catchUp = publishing.catchUp(() -> {
                if (reads.incrementAndGet() == 2) {
                    throw new IllegalStateException("no database");
                }
                return List.of();
            });
            assertThat(catchUp.join(Duration.ofSeconds(10))).isTrue();

            later.next().task().run();
            Later.Delayed retry = later.next();
            retry.task().run();

            assertThat(retry.delay()).isEqualTo(Duration.ofSeconds(30));
            assertThat(later.next().delay()).isEqualTo(Duration.ofHours(1));
            assertThat(later.asked).isEmpty();
        }
    }

    @Test
    void a_catch_up_that_cannot_read_the_languages_ends_quietly() throws InterruptedException {
        AtomicReference<Throwable> escaped = new AtomicReference<>();
        CountDownLatch registered = new CountDownLatch(1);
        List<String> asked = new CopyOnWriteArrayList<>();
        AtomicInteger reads = new AtomicInteger();

        PackPublishing publishing = new PackPublishing(
                language -> {
                    asked.add(language);
                    return Result.ok(new PackPublication.UpToDate());
                },
                new Later());
        Thread catchUp = publishing.catchUp(() -> {
            await(registered);
            reads.incrementAndGet();
            throw new IllegalStateException("no database");
        });
        catchUp.setUncaughtExceptionHandler((thread, error) -> escaped.set(error));
        registered.countDown();

        assertThat(catchUp.join(Duration.ofSeconds(10))).isTrue();
        publishing.close();
        assertThat(reads).hasValue(1);
        assertThat(escaped.get()).isNull();
        assertThat(asked).isEmpty();
    }

    @Test
    void a_run_that_found_the_lock_taken_is_asked_for_again() {
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger runs = new AtomicInteger();
        try (PackPublishing publishing = new PackPublishing(language -> {
            int run = runs.incrementAndGet();
            done.countDown();
            return Result.ok(run == 1 ? new PackPublication.Busy() : new PackPublication.UpToDate());
        })) {
            publishing.accept("zxx");
            await(done);
        }

        assertThat(runs).hasValue(2);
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
