package werger.adapters.dengjen;

import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import werger.domain.BaseVoice;
import werger.domain.Speech;
import werger.ports.PhonemeSynthesizer;
import werger.ports.Result;
import werger.ports.SynthesisError;
import werger.ports.VoiceCatalogue;

/**
 * The voices installed in the engine's voice directory. Each is loaded once and its descriptor kept, and loaded again if
 * the engine restarts and forgets it. Listing and loading share one time limit per request.
 */
public class DengjenBaseVoices implements VoiceCatalogue, PhonemeSynthesizer {
    private final DengjenCalls calls;
    private final String voicesDir;
    private final LongSupplier ticker;
    private final VoiceLoads loads;

    /**
     * Uses the voices under {@code voicesDir} on the engine's machine.
     *
     * @param channel the connection to the engine
     * @param voicesDir the engine's voice directory as the server sees it; blank when there are no base voices
     * @param deadline how long a request may take to list and load voices, and how long one synthesis may take
     */
    public DengjenBaseVoices(Channel channel, String voicesDir, Duration deadline) {
        this(channel, voicesDir, deadline, System::nanoTime);
    }

    DengjenBaseVoices(Channel channel, String voicesDir, Duration deadline, LongSupplier ticker) {
        this.calls = new DengjenCalls(channel, deadline);
        this.voicesDir = voicesDir.strip();
        this.ticker = ticker;
        this.loads = new VoiceLoads(calls, ticker);
    }

    @Override
    public Result<SynthesisError, List<BaseVoice>> voices() {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        RequestTime time = requestTime();
        try {
            return listed(installed(time), time);
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
    }

    // One voice that fails to load must not hide the others, and a voice that is gone is no failure of the list.
    private Result<SynthesisError, List<BaseVoice>> listed(List<DengjenProto.Installed> voices, RequestTime time) {
        List<Result<Status, Optional<BaseVoice>>> attempts = voices.stream()
                .map(voice -> catalogued(voice, loads.listed(voice.key(), path(voice), time)))
                .toList();
        boolean read = attempts.stream().anyMatch(attempt -> attempt.fold(_ -> false, _ -> true));
        Optional<Status> failure = attempts.stream()
                .flatMap(attempt -> attempt.fold(Stream::of, _ -> Stream.<Status>empty()))
                .filter(status -> status.getCode() != Status.Code.NOT_FOUND)
                .findFirst();
        return failure.filter(_ -> !read)
                .map(DengjenBaseVoices::<List<BaseVoice>>unavailable)
                .orElseGet(() -> Result.ok(withSounds(attempts)));
    }

    private static List<BaseVoice> withSounds(List<Result<Status, Optional<BaseVoice>>> attempts) {
        return attempts.stream()
                .flatMap(attempt -> attempt.fold(_ -> Stream.<BaseVoice>empty(), Optional::stream))
                .toList();
    }

    private static Result<Status, Optional<BaseVoice>> catalogued(
            DengjenProto.Installed installed, Result<Status, VoiceLoads.Loaded> load) {
        return load.fold(
                Result::err,
                found -> Result.ok(Optional.of(new BaseVoice(
                                installed.key(),
                                installed.language(),
                                found.voice().soundSet()))
                        .filter(voice -> !voice.soundSet().isEmpty())));
    }

    @Override
    public Result<SynthesisError, Optional<BaseVoice>> voice(String key) {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        RequestTime time = requestTime();
        try {
            return installed(key, time)
                    .map(installed -> single(catalogued(installed, loads.asked(key, path(installed), time))))
                    .orElseGet(() -> Result.ok(Optional.empty()));
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
    }

    private static Result<SynthesisError, Optional<BaseVoice>> single(Result<Status, Optional<BaseVoice>> attempt) {
        return attempt.fold(
                status -> status.getCode() == Status.Code.NOT_FOUND ? Result.ok(Optional.empty()) : unavailable(status),
                Result::ok);
    }

    @Override
    public Result<SynthesisError, Speech> speak(String voiceKey, List<String> phonemes) {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        String joined = String.join("", phonemes);
        try {
            return descriptor(voiceKey)
                    .<Result<SynthesisError, Speech>>map(load ->
                            load.fold(DengjenBaseVoices::notLoaded, voice -> speakRetrying(voiceKey, voice, joined)))
                    .orElseGet(DengjenBaseVoices::notInstalled);
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
    }

    private static <T> Result<SynthesisError, T> noDirectory() {
        return Result.err(new SynthesisError.Unavailable("no voice directory is configured"));
    }

    private static <T> Result<SynthesisError, T> notInstalled() {
        return Result.err(new SynthesisError.Unavailable("the voice is not installed"));
    }

    private static <T> Result<SynthesisError, T> notLoaded(Status status) {
        return status.getCode() == Status.Code.NOT_FOUND ? notInstalled() : unavailable(status);
    }

    // A listing or a load that fails says nothing about the request, so trying later may work.
    private static <T> Result<SynthesisError, T> unavailable(Status status) {
        return Result.err(new SynthesisError.Unavailable(DengjenGrpcSynthesizer.detail(status)));
    }

    private Result<SynthesisError, Speech> speakRetrying(String key, VoiceLoads.Loaded voice, String phonemes) {
        try {
            return Result.ok(speakWith(voice, phonemes));
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode() == Status.Code.NOT_FOUND
                    ? speakAfterReload(key, voice, phonemes)
                    : Result.err(DengjenGrpcSynthesizer.error(e.getStatus()));
        }
    }

    private Result<SynthesisError, Speech> speakAfterReload(String key, VoiceLoads.Loaded stale, String phonemes) {
        return loads.again(key, stale, requestTime())
                .fold(DengjenBaseVoices::unavailable, fresh -> speakOnce(fresh, phonemes));
    }

    private Result<SynthesisError, Speech> speakOnce(VoiceLoads.Loaded voice, String phonemes) {
        try {
            return Result.ok(speakWith(voice, phonemes));
        } catch (StatusRuntimeException e) {
            return Result.err(DengjenGrpcSynthesizer.error(e.getStatus()));
        }
    }

    private Speech speakWith(VoiceLoads.Loaded voice, String phonemes) {
        return calls.synthesize(
                voice.voice(), DengjenProto.Utterance.ofPhonemes(voice.voice().key(), phonemes));
    }

    private RequestTime requestTime() {
        return new RequestTime(calls.deadline(), ticker);
    }

    private List<DengjenProto.Installed> installed(RequestTime time) {
        return calls.installed(time.left()).stream()
                .filter(voice -> fileName(voice.key()) && fileName(voice.modelType()))
                .toList();
    }

    // Both become parts of a path on the engine's machine.
    private static boolean fileName(String name) {
        return !name.isEmpty()
                && !name.equals(".")
                && !name.equals("..")
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c));
    }

    private Optional<Result<Status, VoiceLoads.Loaded>> descriptor(String key) {
        RequestTime time = requestTime();
        return loads.loaded(key)
                .map(Result::<Status, VoiceLoads.Loaded>ok)
                .or(() -> installed(key, time).map(installed -> loads.asked(key, path(installed), time)));
    }

    private Optional<DengjenProto.Installed> installed(String key, RequestTime time) {
        return installed(time).stream().filter(voice -> voice.key().equals(key)).findFirst();
    }

    private String path(DengjenProto.Installed installed) {
        String key = installed.key();
        return String.join("/", voicesDir, installed.modelType(), key, key + ".onnx.json");
    }
}
