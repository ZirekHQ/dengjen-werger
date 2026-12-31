package werger.adapters.dengjen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import werger.domain.BaseVoice;
import werger.domain.Speech;
import werger.ports.Result;
import werger.ports.SynthesisError;

@ExtendWith(OutputCaptureExtension.class)
class DengjenBaseVoicesTest {
    private static final Speech SPEECH = new Speech(new byte[] {1, 2}, 22050, 1, 2);
    private static final DengjenProto.Installed FARSI = new DengjenProto.Installed("fa-voice", "piper", "fa_IR");
    private static final DengjenProto.Installed ARABIC = new DengjenProto.Installed("ar-voice", "piper", "ar_JO");
    private static final Set<String> SOUNDS = Set.of("a", "ʃ", "t͡ʃ", "ǝ̃", "𝼆");

    private final List<String> loaded = Collections.synchronizedList(new ArrayList<>());
    private final List<DengjenProto.Utterance> spoken = Collections.synchronizedList(new ArrayList<>());
    private Runnable beforeForgetting = () -> {};
    private final List<DengjenProto.Installed> installed = new ArrayList<>(List.of(FARSI, ARABIC));
    private final Map<String, Status> loadFailures = new HashMap<>();
    private final Map<String, Set<String>> soundSets = new HashMap<>();
    private final AtomicInteger forgetVoiceTimes = new AtomicInteger();
    private Status listFailure;
    private Status synthesisFailure;
    private Runnable whileLoading = () -> {};
    private Server server;
    private ManagedChannel channel;
    private final AtomicLong now = new AtomicLong();
    private Duration limit = Duration.ofSeconds(30);
    private final Set<String> hanging = ConcurrentHashMap.newKeySet();
    private final Map<String, Duration> loadTakes = new ConcurrentHashMap<>();
    private final Map<String, Duration> givenToLoad = new ConcurrentHashMap<>();
    private Duration listingTakes = Duration.ZERO;
    private final ExecutorService tasks =
            Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory());

    private <T> CompletableFuture<T> async(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, tasks);
    }

    @AfterEach
    void stop() {
        // Not close(): it waits without a bound, and a deadlocked caller ignores interrupts.
        tasks.shutdownNow();
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
    }

    private static String path(String key) {
        return "/voices/piper/" + key + "/" + key + ".onnx.json";
    }

    private DengjenBaseVoices engine() throws IOException {
        String name = InProcessServerBuilder.generateName();
        ServerServiceDefinition service = ServerServiceDefinition.builder("dengjen_grpc.DengjenGrpc")
                .addMethod(DengjenProto.LIST_INSTALLED, ServerCalls.asyncUnaryCall((request, response) -> {
                    if (listFailure != null) {
                        response.onError(listFailure.asRuntimeException());
                        return;
                    }
                    advance(listingTakes);
                    response.onNext(installed);
                    response.onCompleted();
                }))
                .addMethod(DengjenProto.LOAD_VOICE, ServerCalls.asyncUnaryCall((path, response) -> {
                    loaded.add(path);
                    givenToLoad.put(
                            path,
                            Duration.ofNanos(Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS)));
                    whileLoading.run();
                    advance(loadTakes.getOrDefault(path, Duration.ZERO));
                    if (hanging.contains(path)) {
                        advance(limit);
                        return;
                    }
                    Status failure = loadFailures.get(path);
                    if (failure != null) {
                        response.onError(failure.asRuntimeException());
                        return;
                    }
                    Set<String> sounds = soundSets.getOrDefault(path, SOUNDS);
                    response.onNext(new DengjenProto.Voice("hash of " + path, 22050, 1, 2, sounds));
                    response.onCompleted();
                }))
                .addMethod(DengjenProto.SYNTHESIZE, ServerCalls.asyncServerStreamingCall((utterance, response) -> {
                    spoken.add(utterance);
                    if (forgetVoiceTimes.getAndDecrement() > 0) {
                        beforeForgetting.run();
                        response.onError(Status.NOT_FOUND.asRuntimeException());
                    } else if (synthesisFailure != null) {
                        response.onError(synthesisFailure.asRuntimeException());
                    } else {
                        response.onNext(new byte[] {1, 2});
                        response.onCompleted();
                    }
                }))
                .build();
        server = InProcessServerBuilder.forName(name)
                .directExecutor()
                .addService(service)
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        return new DengjenBaseVoices(channel, " /voices ", limit, now::get);
    }

    private void advance(Duration time) {
        now.addAndGet(time.toNanos());
    }

    /**
     * Returns true once a second caller waits for the running load, or starts its own load. Returns false when neither
     * happens within two seconds, which is shorter than the client deadline.
     */
    private boolean secondCallerArrives() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (loaded.size() < 2 && !aThreadWaitsForALoad()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return true;
    }

    private static boolean aThreadWaitsForALoad() {
        return Arrays.stream(ManagementFactory.getThreadMXBean().dumpAllThreads(false, false))
                .filter(thread -> String.valueOf(thread.getLockName()).contains("CompletableFuture$Signaller"))
                .anyMatch(thread -> Arrays.stream(thread.getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals("werger.adapters.dengjen.VoiceLoads")));
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the condition never held");
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("never released");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // Holds the first load of fa-voice until released.
    private CountDownLatch[] holdFirstLoad() {
        CountDownLatch[] held = {new CountDownLatch(1), new CountDownLatch(1)};
        AtomicBoolean first = new AtomicBoolean(true);
        whileLoading = () -> {
            if (loaded.getLast().equals(path("fa-voice")) && first.getAndSet(false)) {
                held[0].countDown();
                await(held[1]);
            }
        };
        return held;
    }

    private static void assertTimedOut(Result<SynthesisError, ?> result) {
        assertThat(result.fold(Object::toString, Object::toString)).contains("DEADLINE_EXCEEDED");
    }

    private void afterThePause() {
        advance(Duration.ofMinutes(1));
    }

    @Test
    void anEngineThatDoesNotAnswerCostsOneLimitNotOnePerVoice() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        hanging.addAll(List.of(path("fa-voice"), path("ar-voice")));

        assertTimedOut(voices.voices());
        assertThat(loaded).containsExactly(path("fa-voice"));
    }

    @Test
    void eachCallGetsOnlyTheTimeThatRemains() throws IOException {
        DengjenBaseVoices voices = engine();
        listingTakes = Duration.ofSeconds(20);

        ok(voices.voices());

        assertThat(givenToLoad.get(path("fa-voice"))).isLessThanOrEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void aListDoesNotWaitForTheRetryOfAVoiceThatFailed() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        voices.voices();
        afterThePause();
        CountDownLatch[] held = holdFirstLoad();
        var retry = async(voices::voices);
        await(held[0]);

        var other = async(voices::voices);

        assertThat(other)
                .succeedsWithin(Duration.ofSeconds(3))
                .satisfies(result ->
                        assertThat(ok(result)).extracting(BaseVoice::key).containsExactly("ar-voice"));
        assertThat(retry).isNotDone();
        held[1].countDown();
        assertThat(retry).succeedsWithin(Duration.ofSeconds(5));
        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"), path("fa-voice"));
    }

    @Test
    void anEngineWithoutAFreeSlotSaysNothingAboutTheVoice() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.RESOURCE_EXHAUSTED);
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        loadFailures.clear();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void aHungVoiceAfterAnEngineFaultIsStillPaused() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.UNAVAILABLE);
        loadTakes.put(path("fa-voice"), Duration.ofMillis(400));
        hanging.add(path("ar-voice"));
        voices.voices();
        assertThat(givenToLoad.get(path("ar-voice"))).isLessThanOrEqualTo(Duration.ofMillis(600));

        voices.voices();

        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"), path("fa-voice"));
    }

    @Test
    void aHungVoiceAfterASlowEngineFaultIsTriedAgain() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.UNAVAILABLE);
        loadTakes.put(path("fa-voice"), Duration.ofMillis(600));
        hanging.add(path("ar-voice"));
        voices.voices();
        hanging.clear();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
    }

    @Test
    void aHungVoiceAfterAFailedVoiceIsTriedAgain() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        loadTakes.put(path("fa-voice"), Duration.ofMillis(400));
        hanging.add(path("ar-voice"));
        voices.voices();
        hanging.clear();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
    }

    @Test
    void aBlockedLogDoesNotBlockARequestForAnotherVoice() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        CountDownLatch[] held = {new CountDownLatch(1), new CountDownLatch(1)};
        var log = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(VoiceLoads.class);
        var appender = blockingAppender(held);
        log.addAppender(appender);
        try {
            var failing = async(() -> voices.voice("fa-voice"));
            await(held[0]);

            assertThat(async(() -> voices.voice("ar-voice")))
                    .succeedsWithin(Duration.ofSeconds(3))
                    .isEqualTo(Result.ok(Optional.of(new BaseVoice("ar-voice", "ar_JO", SOUNDS))));
            held[1].countDown();
            assertThat(failing).succeedsWithin(Duration.ofSeconds(5));
        } finally {
            held[1].countDown();
            log.detachAppender(appender);
        }
    }

    private static AppenderBase<ILoggingEvent> blockingAppender(CountDownLatch[] held) {
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                held[0].countDown();
                await(held[1]);
            }
        };
        appender.start();
        return appender;
    }

    @Test
    void theVoicesFoundBeforeTheLimitAreReturned() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        hanging.add(path("ar-voice"));

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice");
    }

    @Test
    void aVoiceThatUsesUpTheLimitLetsTheNextRequestReachTheOthers() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        hanging.add(path("fa-voice"));
        assertTimedOut(voices.voices());

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"));
    }

    @Test
    void aVoiceThatOnlyHadTheRestOfTheLimitIsTriedAgain() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        loadTakes.put(path("fa-voice"), Duration.ofMillis(600));
        hanging.add(path("ar-voice"));
        voices.voices();
        hanging.clear();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void anEngineThatIsNotReachableSaysNothingAboutTheVoice() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.UNAVAILABLE);
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        loadFailures.clear();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void aFailedVoiceIsLoadedAndLoggedOncePerPause(CapturedOutput output) throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        voices.voices();
        advance(Duration.ofSeconds(59));
        voices.voices();
        voices.voices();

        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"));
        assertThat(output.getOut().split("cannot load the installed voice", -1)).hasSize(2);
        advance(Duration.ofSeconds(1));
        voices.voices();
        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"), path("fa-voice"));
        assertThat(output.getOut().split("cannot load the installed voice", -1)).hasSize(3);
    }

    @Test
    void aPausedFailureStillFailsAListWithNoOtherVoice() throws IOException {
        DengjenBaseVoices voices = engine();
        installed.remove(ARABIC);
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        var failure = Result.err(new SynthesisError.Unavailable("INTERNAL"));

        assertThat(voices.voices()).isEqualTo(failure);
        assertThat(voices.voices()).isEqualTo(failure);
        assertThat(loaded).hasSize(1);
    }

    @Test
    void aDirectRequestTriesAPausedVoiceAndSuccessEndsThePause() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL);
        voices.voices();
        loadFailures.clear();

        assertThat(voices.speak("fa-voice", List.of("a"))).isEqualTo(Result.ok(SPEECH));
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void aVoiceWithoutSoundsAndAFailedVoiceGiveAnEmptyListNotAnError() throws IOException {
        DengjenBaseVoices voices = engine();
        soundSets.put(path("fa-voice"), Set.of());
        loadFailures.put(path("ar-voice"), Status.INTERNAL);

        assertThat(ok(voices.voices())).isEmpty();
    }

    @Test
    void aRequestForAnotherVoiceDoesNotWaitForALoad() throws IOException {
        DengjenBaseVoices voices = engine();
        CountDownLatch[] held = holdFirstLoad();
        var slow = async(() -> voices.voice("fa-voice"));
        await(held[0]);

        var other = async(() -> voices.voice("ar-voice"));

        assertThat(other)
                .succeedsWithin(Duration.ofSeconds(3))
                .isEqualTo(Result.ok(Optional.of(new BaseVoice("ar-voice", "ar_JO", SOUNDS))));
        assertThat(slow).isNotDone();
        held[1].countDown();
        assertThat(slow).succeedsWithin(Duration.ofSeconds(5));
    }

    @Test
    void aWaitForAnotherRequestsLoadEndsAtTheLimit() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        CountDownLatch[] held = holdFirstLoad();
        var slow = async(() -> voices.voice("fa-voice"));
        await(held[0]);

        var waiting = async(() -> voices.voice("fa-voice"));

        assertThat(waiting).succeedsWithin(Duration.ofSeconds(4)).satisfies(DengjenBaseVoicesTest::assertTimedOut);
        held[1].countDown();
        assertThat(slow).succeedsWithin(Duration.ofSeconds(5));
    }

    @Test
    void aHungVoiceAfterAWaitForAnotherRequestIsTriedAgain() throws IOException {
        limit = Duration.ofSeconds(1);
        DengjenBaseVoices voices = engine();
        CountDownLatch[] held = holdFirstLoad();
        hanging.add(path("ar-voice"));
        var other = async(() -> voices.voice("fa-voice"));
        await(held[0]);
        var list = async(voices::voices);
        await(DengjenBaseVoicesTest::aThreadWaitsForALoad);
        advance(Duration.ofMillis(400));

        held[1].countDown();

        assertThat(other).succeedsWithin(Duration.ofSeconds(5));
        assertThat(list).succeedsWithin(Duration.ofSeconds(5));
        hanging.clear();
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).contains("ar-voice");
    }

    @Test
    void anInterruptedWaitKeepsTheInterruptAndLeavesTheLoadRunning() throws Exception {
        DengjenBaseVoices voices = engine();
        CountDownLatch[] held = holdFirstLoad();
        var slow = async(() -> voices.voice("fa-voice"));
        await(held[0]);
        var interrupted = new CompletableFuture<Boolean>();
        Thread waiter = Thread.ofPlatform().daemon().start(() -> {
            voices.voice("fa-voice");
            interrupted.complete(Thread.currentThread().isInterrupted());
        });
        await(DengjenBaseVoicesTest::aThreadWaitsForALoad);

        waiter.interrupt();

        assertThat(interrupted).succeedsWithin(Duration.ofSeconds(3)).isEqualTo(true);
        held[1].countDown();
        assertThat(slow).succeedsWithin(Duration.ofSeconds(5));
        assertThat(loaded).hasSize(1);
    }

    @Test
    void aWaiterWithTimeLeftLoadsTheVoiceWhenTheLoadersTimeRanOut() throws IOException {
        DengjenBaseVoices voices = engine();
        CountDownLatch[] held = holdFirstLoad();
        loadFailures.put(path("fa-voice"), Status.DEADLINE_EXCEEDED);
        var first = async(() -> voices.voice("fa-voice"));
        await(held[0]);
        var second = async(() -> voices.voice("fa-voice"));
        await(DengjenBaseVoicesTest::aThreadWaitsForALoad);
        whileLoading = () -> loadFailures.clear();

        held[1].countDown();

        assertThat(first).succeedsWithin(Duration.ofSeconds(5));
        assertThat(second)
                .succeedsWithin(Duration.ofSeconds(5))
                .isEqualTo(Result.ok(Optional.of(new BaseVoice("fa-voice", "fa_IR", SOUNDS))));
    }

    @Test
    void aLoadThatThrowsIsNotLeftRunning() throws IOException {
        engine();
        AtomicBoolean broken = new AtomicBoolean(true);
        ClientInterceptor failsOnce = new ClientInterceptor() {
            @Override
            public <Q, A> ClientCall<Q, A> interceptCall(
                    MethodDescriptor<Q, A> method, CallOptions options, Channel next) {
                if (method == (MethodDescriptor<?, ?>) DengjenProto.LOAD_VOICE && broken.getAndSet(false)) {
                    throw new IllegalStateException("broken");
                }
                return next.newCall(method, options);
            }
        };
        DengjenBaseVoices voices =
                new DengjenBaseVoices(ClientInterceptors.intercept(channel, failsOnce), "/voices", limit, now::get);

        assertThatThrownBy(() -> voices.voice("fa-voice")).hasMessage("broken");

        assertThat(voices.voice("fa-voice"))
                .isEqualTo(Result.ok(Optional.of(new BaseVoice("fa-voice", "fa_IR", SOUNDS))));
    }

    private static List<BaseVoice> ok(Result<SynthesisError, List<BaseVoice>> result) {
        return result.fold(
                error -> {
                    throw new AssertionError(error.toString());
                },
                voices -> voices);
    }

    @Test
    void installedVoicesComeWithTheirSoundSetsUnderTheirInstalledKeys() throws IOException {
        assertThat(ok(engine().voices()))
                .containsExactly(
                        new BaseVoice("fa-voice", "fa_IR", SOUNDS), new BaseVoice("ar-voice", "ar_JO", SOUNDS));
        assertThat(loaded).containsExactly(path("fa-voice"), path("ar-voice"));
    }

    @Test
    void aSecondCallOnlyLists() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.voices();
        installed.removeLast();

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice");
        assertThat(loaded).hasSize(2);
    }

    @Test
    void twoThreadsThatAskAtOnceLoadEachVoiceOnce() throws IOException {
        DengjenBaseVoices voices = engine();
        AtomicBoolean firstLoad = new AtomicBoolean(true);
        var arrived = new CompletableFuture<Boolean>();
        whileLoading = () -> {
            if (firstLoad.getAndSet(false)) {
                arrived.complete(secondCallerArrives());
            }
        };

        var first = async(voices::voices);
        var second = async(voices::voices);

        assertThat(arrived)
                .succeedsWithin(Duration.ofSeconds(10))
                .as("the second caller reached the load")
                .isEqualTo(true);
        assertBothVoices(first);
        assertBothVoices(second);
        assertThat(loaded).containsExactlyInAnyOrder(path("fa-voice"), path("ar-voice"));
    }

    private static void assertBothVoices(CompletableFuture<Result<SynthesisError, List<BaseVoice>>> listing) {
        assertThat(listing)
                .succeedsWithin(Duration.ofSeconds(10))
                .satisfies(result -> assertThat(ok(result)).hasSize(2));
    }

    @Test
    void aVoiceWithoutSoundsIsLeftOut() throws IOException {
        DengjenBaseVoices voices = engine();
        soundSets.put(path("fa-voice"), Set.of());

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
    }

    @Test
    void aVoiceThatCannotBeFoundIsLeftOut() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.NOT_FOUND);

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
    }

    @Test
    void aVoiceThatFailsToLoadIsLeftOutLoggedAndTriedAgain(CapturedOutput output) throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.INTERNAL.withDescription("no memory left"));

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        assertThat(output).contains("fa-voice", "INTERNAL: no memory left");
        loadFailures.clear();
        afterThePause();
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void theListFailsWhenAVoiceFailsAndNoneLoads() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.NOT_FOUND);
        loadFailures.put(path("ar-voice"), Status.INTERNAL);

        assertThat(voices.voices()).isEqualTo(Result.err(new SynthesisError.Unavailable("INTERNAL")));
    }

    @Test
    void anEngineWithoutAVoiceDirectoryIsUnavailableNotRejected() throws IOException {
        DengjenBaseVoices voices = engine();
        listFailure = Status.FAILED_PRECONDITION;

        assertThat(voices.voices()).isEqualTo(Result.err(new SynthesisError.Unavailable("FAILED_PRECONDITION")));
        assertThat(voices.speak("fa-voice", List.of("a")))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("FAILED_PRECONDITION")));
    }

    @Test
    void keysAndModelTypesThatAreNotPlainFileNamesAreLeftOut() throws IOException {
        DengjenBaseVoices voices = engine();
        installed.clear();
        for (String unsafe : List.of("", ".", "..", "a/b", "a\\b", "a\nb", "a\u0000b")) {
            installed.add(new DengjenProto.Installed(unsafe, "piper", "fa_IR"));
            installed.add(new DengjenProto.Installed("fa-voice", unsafe, "fa_IR"));
        }

        assertThat(ok(voices.voices())).isEmpty();
        assertThat(loaded).isEmpty();
    }

    @Test
    void phonemesAreJoinedAndSpokenInTheEnginesVoiceKey() throws IOException {
        Result<SynthesisError, Speech> result = engine().speak("fa-voice", List.of("t͡ʃ", "a", " ", "ʃ"));

        assertThat(result).isEqualTo(Result.ok(SPEECH));
        assertThat(spoken).containsExactly(DengjenProto.Utterance.ofPhonemes("hash of " + path("fa-voice"), "t͡ʃa ʃ"));
        assertThat(loaded).containsExactly(path("fa-voice"));
    }

    @Test
    void aVoiceThatIsNotInstalledCannotSpeak() throws IOException {
        assertThat(engine().speak("removed", List.of("a")))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("the voice is not installed")));
        assertThat(loaded).isEmpty();
    }

    private static void awaitBoth(CountDownLatch latch) {
        latch.countDown();
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the other request never arrived");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void twoRequestsThatFindTheSameVoiceForgottenLoadItAgainOnce() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.speak("fa-voice", List.of("a"));
        CountDownLatch bothRefused = new CountDownLatch(2);
        beforeForgetting = () -> awaitBoth(bothRefused);
        forgetVoiceTimes.set(2);

        var first = async(() -> voices.speak("fa-voice", List.of("a")));
        var second = async(() -> voices.speak("fa-voice", List.of("a")));

        assertThat(first).succeedsWithin(Duration.ofSeconds(10)).isEqualTo(Result.ok(SPEECH));
        assertThat(second).succeedsWithin(Duration.ofSeconds(10)).isEqualTo(Result.ok(SPEECH));
        assertThat(loaded).containsExactly(path("fa-voice"), path("fa-voice"));
    }

    @Test
    void aRefusalThatArrivesAfterTheReloadUsesTheReloadedVoice() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.speak("fa-voice", List.of("a"));
        CountDownLatch refused = new CountDownLatch(1);
        CountDownLatch reloaded = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        beforeForgetting = () -> {
            if (first.getAndSet(false)) {
                refused.countDown();
                await(reloaded);
            }
        };
        forgetVoiceTimes.set(2);
        var late = async(() -> voices.speak("fa-voice", List.of("a")));
        await(refused);

        assertThat(voices.speak("fa-voice", List.of("a"))).isEqualTo(Result.ok(SPEECH));
        reloaded.countDown();

        assertThat(late).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(Result.ok(SPEECH));
        assertThat(loaded).containsExactly(path("fa-voice"), path("fa-voice"));
    }

    @Test
    void noLoadStartsAfterTheListingUsedUpTheLimit() throws IOException {
        DengjenBaseVoices voices = engine();
        listingTakes = limit;

        assertTimedOut(voices.voices());
        assertThat(loaded).isEmpty();
        listingTakes = Duration.ZERO;
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void aForgottenVoiceThatCannotBeLoadedAgainIsDropped() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.speak("fa-voice", List.of("a"));
        loadFailures.put(path("fa-voice"), Status.NOT_FOUND);
        forgetVoiceTimes.set(1);

        assertThat(voices.speak("fa-voice", List.of("a")))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("NOT_FOUND")));
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        assertThat(voices.voice("fa-voice")).isEqualTo(Result.ok(Optional.empty()));
    }

    @Test
    void oneVoiceIsAskedForWithoutLoadingTheOthers() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("ar-voice"), Status.INTERNAL);

        assertThat(voices.voice("fa-voice"))
                .isEqualTo(Result.ok(Optional.of(new BaseVoice("fa-voice", "fa_IR", SOUNDS))));
        assertThat(voices.voice("removed")).isEqualTo(Result.ok(Optional.empty()));
        assertThat(loaded).containsExactly(path("fa-voice"));
        assertThat(voices.voice("ar-voice")).isEqualTo(Result.err(new SynthesisError.Unavailable("INTERNAL")));
    }

    @Test
    void anAskedForKeyIsNeverReadAsAPath() throws IOException {
        DengjenBaseVoices voices = engine();

        assertThat(List.of("", " ", "../fa-voice", "x/../fa-voice", "./fa-voice", "/etc/passwd", "fa-voice\0"))
                .allSatisfy(key -> assertThat(voices.voice(key)).isEqualTo(Result.ok(Optional.empty())));
        assertThat(loaded).isEmpty();
    }

    @Test
    void aSingleVoiceThatIsGoneOrHasNoSoundsIsAbsent() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.voice("fa-voice");
        installed.remove(FARSI);
        soundSets.put(path("ar-voice"), Set.of());

        assertThat(voices.voice("fa-voice")).isEqualTo(Result.ok(Optional.empty()));
        assertThat(voices.voice("ar-voice")).isEqualTo(Result.ok(Optional.empty()));
        listFailure = Status.FAILED_PRECONDITION;
        assertThat(voices.voice("ar-voice"))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("FAILED_PRECONDITION")));
        assertThat(new DengjenBaseVoices(channel, "", Duration.ofSeconds(5)).voice("ar-voice"))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("no voice directory is configured")));
    }

    @Test
    void aVoiceTheEngineForgotIsLoadedAgainOnce() throws IOException {
        DengjenBaseVoices voices = engine();
        voices.speak("fa-voice", List.of("a"));
        forgetVoiceTimes.set(1);

        assertThat(voices.speak("fa-voice", List.of("a"))).isEqualTo(Result.ok(SPEECH));
        assertThat(loaded).hasSize(2);
        forgetVoiceTimes.set(2);
        assertThat(voices.speak("fa-voice", List.of("a")))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("NOT_FOUND")));
        assertThat(loaded).hasSize(3);
    }

    @Test
    void phonemesTheEngineRefusesAreRejected() throws IOException {
        DengjenBaseVoices voices = engine();
        synthesisFailure = Status.INVALID_ARGUMENT.withDescription("unknown symbol");

        assertThat(voices.speak("fa-voice", List.of("a")))
                .isEqualTo(Result.err(new SynthesisError.Rejected("INVALID_ARGUMENT: unknown symbol")));
    }

    @Test
    void withoutAVoiceDirectoryThereAreNoBaseVoices() {
        DengjenBaseVoices voices = new DengjenBaseVoices(channel, "  ", Duration.ofSeconds(5));
        var none = Result.err(new SynthesisError.Unavailable("no voice directory is configured"));

        assertThat(voices.voices()).isEqualTo(none);
        assertThat(voices.speak("fa-voice", List.of("a"))).isEqualTo(none);
    }

    @Test
    void anEngineThatIsNotRunningIsUnavailable() {
        ManagedChannel nowhere =
                InProcessChannelBuilder.forName("no-such-engine").build();
        try {
            DengjenBaseVoices voices = new DengjenBaseVoices(nowhere, "/voices", Duration.ofSeconds(5));

            assertThat(voices.voices()).isInstanceOf(Result.Err.class);
            assertThat(voices.speak("fa-voice", List.of("a")))
                    .extracting(result -> ((Result.Err<SynthesisError, Speech>) result).error())
                    .isInstanceOf(SynthesisError.Unavailable.class);
        } finally {
            nowhere.shutdownNow();
        }
    }
}
