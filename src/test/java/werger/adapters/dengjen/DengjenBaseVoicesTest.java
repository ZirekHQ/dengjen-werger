package werger.adapters.dengjen;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.ManagedChannel;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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

    @AfterEach
    void stop() {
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
                    response.onNext(installed);
                    response.onCompleted();
                }))
                .addMethod(DengjenProto.LOAD_VOICE, ServerCalls.asyncUnaryCall((path, response) -> {
                    loaded.add(path);
                    whileLoading.run();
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
        return new DengjenBaseVoices(channel, " /voices ", Duration.ofSeconds(5));
    }

    /**
     * Returns true once a second caller blocks on the monitor that the loading thread holds, or starts its own load.
     * Returns false when neither happens within two seconds, which is shorter than the client deadline.
     */
    private boolean secondCallerArrives() {
        long loader = Thread.currentThread().threadId();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (loaded.size() < 2 && !blocksAThread(loader)) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return true;
    }

    private static boolean blocksAThread(long owner) {
        return Arrays.stream(ManagementFactory.getThreadMXBean().dumpAllThreads(false, false))
                .anyMatch(thread -> thread.getLockOwnerId() == owner);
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
        // Not closed: close() waits without a bound, and a deadlocked caller ignores interrupts.
        var threads =
                Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());

        var first = CompletableFuture.supplyAsync(voices::voices, threads);
        var second = CompletableFuture.supplyAsync(voices::voices, threads);
        threads.shutdown();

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
        loadFailures.put(path("fa-voice"), Status.RESOURCE_EXHAUSTED.withDescription("no memory left"));

        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("ar-voice");
        assertThat(output).contains("fa-voice", "RESOURCE_EXHAUSTED: no memory left");
        loadFailures.clear();
        assertThat(ok(voices.voices())).extracting(BaseVoice::key).containsExactly("fa-voice", "ar-voice");
    }

    @Test
    void theListFailsWhenAVoiceFailsAndNoneLoads() throws IOException {
        DengjenBaseVoices voices = engine();
        loadFailures.put(path("fa-voice"), Status.NOT_FOUND);
        loadFailures.put(path("ar-voice"), Status.RESOURCE_EXHAUSTED);

        assertThat(voices.voices()).isEqualTo(Result.err(new SynthesisError.Unavailable("RESOURCE_EXHAUSTED")));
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

        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = CompletableFuture.supplyAsync(() -> voices.speak("fa-voice", List.of("a")), threads);
            var second = CompletableFuture.supplyAsync(() -> voices.speak("fa-voice", List.of("a")), threads);

            assertThat(first.join()).isEqualTo(Result.ok(SPEECH));
            assertThat(second.join()).isEqualTo(Result.ok(SPEECH));
        }
        assertThat(loaded).containsExactly(path("fa-voice"), path("fa-voice"));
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
        loadFailures.put(path("ar-voice"), Status.RESOURCE_EXHAUSTED);

        assertThat(voices.voice("fa-voice"))
                .isEqualTo(Result.ok(Optional.of(new BaseVoice("fa-voice", "fa_IR", SOUNDS))));
        assertThat(voices.voice("removed")).isEqualTo(Result.ok(Optional.empty()));
        assertThat(loaded).containsExactly(path("fa-voice"));
        assertThat(voices.voice("ar-voice"))
                .isEqualTo(Result.err(new SynthesisError.Unavailable("RESOURCE_EXHAUSTED")));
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
