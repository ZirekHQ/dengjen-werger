package werger.adapters.dengjen;

import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import werger.domain.BaseVoice;
import werger.domain.Speech;
import werger.ports.PhonemeSynthesizer;
import werger.ports.Result;
import werger.ports.SynthesisError;
import werger.ports.VoiceCatalogue;

/**
 * The voices installed in the engine's voice directory. Each is loaded once and its descriptor kept, and loaded again if
 * the engine restarts and forgets it.
 */
public class DengjenBaseVoices implements VoiceCatalogue, PhonemeSynthesizer {
    private static final Logger LOG = LoggerFactory.getLogger(DengjenBaseVoices.class);

    private final DengjenCalls calls;
    private final String voicesDir;
    private final Map<String, Loaded> loaded = new ConcurrentHashMap<>();

    private record Loaded(String path, DengjenProto.Voice voice) {}

    /**
     * Uses the voices under {@code voicesDir} on the engine's machine.
     *
     * @param channel the connection to the engine
     * @param voicesDir the engine's voice directory as the server sees it; blank when there are no base voices
     * @param deadline how long one call may take
     */
    public DengjenBaseVoices(Channel channel, String voicesDir, Duration deadline) {
        this.calls = new DengjenCalls(channel, deadline);
        this.voicesDir = voicesDir.strip();
    }

    @Override
    public Result<SynthesisError, List<BaseVoice>> voices() {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        try {
            return Result.ok(installed().stream()
                    .flatMap(voice -> catalogued(voice).stream())
                    .toList());
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
    }

    @Override
    public Result<SynthesisError, Speech> speak(String voiceKey, List<String> phonemes) {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        Optional<Loaded> voice;
        try {
            voice = descriptor(voiceKey);
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
        return voice.map(found -> speakRetrying(voiceKey, found, String.join("", phonemes)))
                .orElseGet(() -> Result.err(new SynthesisError.Unavailable("the voice is not installed")));
    }

    private static <T> Result<SynthesisError, T> noDirectory() {
        return Result.err(new SynthesisError.Unavailable("no voice directory is configured"));
    }

    // A listing or a load that fails says nothing about the request, so trying later may work.
    private static <T> Result<SynthesisError, T> unavailable(Status status) {
        return Result.err(new SynthesisError.Unavailable(DengjenGrpcSynthesizer.detail(status)));
    }

    private Result<SynthesisError, Speech> speakRetrying(String key, Loaded voice, String phonemes) {
        try {
            return Result.ok(speakWith(voice, phonemes));
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode() == Status.Code.NOT_FOUND
                    ? speakAfterReload(key, voice, phonemes)
                    : Result.err(DengjenGrpcSynthesizer.error(e.getStatus()));
        }
    }

    private Result<SynthesisError, Speech> speakAfterReload(String key, Loaded stale, String phonemes) {
        Loaded fresh;
        try {
            fresh = reload(key, stale);
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
        try {
            return Result.ok(speakWith(fresh, phonemes));
        } catch (StatusRuntimeException e) {
            return Result.err(DengjenGrpcSynthesizer.error(e.getStatus()));
        }
    }

    private Speech speakWith(Loaded voice, String phonemes) {
        return calls.synthesize(
                voice.voice(), DengjenProto.Utterance.ofPhonemes(voice.voice().key(), phonemes));
    }

    private List<DengjenProto.Installed> installed() {
        return calls.installed().stream()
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

    private Optional<BaseVoice> catalogued(DengjenProto.Installed installed) {
        return loadedOnce(installed)
                .map(found -> new BaseVoice(
                        installed.key(), installed.language(), found.voice().soundSet()))
                .filter(voice -> !voice.soundSet().isEmpty());
    }

    private Optional<Loaded> descriptor(String key) {
        return Optional.ofNullable(loaded.get(key))
                .or(() -> installed().stream()
                        .filter(voice -> voice.key().equals(key))
                        .findFirst()
                        .flatMap(this::loadedOnce));
    }

    private Optional<Loaded> loadedOnce(DengjenProto.Installed installed) {
        return Optional.ofNullable(loaded.get(installed.key())).or(() -> load(installed));
    }

    private synchronized Optional<Loaded> load(DengjenProto.Installed installed) {
        String key = installed.key();
        String path = String.join("/", voicesDir, installed.modelType(), key, key + ".onnx.json");
        try {
            Loaded known = loaded.get(key);
            Loaded found = known != null ? known : new Loaded(path, calls.load(path));
            loaded.put(key, found);
            return Optional.of(found);
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.NOT_FOUND) {
                throw e;
            }
            LOG.warn("the engine cannot load the installed voice {}", key);
            return Optional.empty();
        }
    }

    // Another request may have loaded the voice again while this one waited.
    private synchronized Loaded reload(String key, Loaded stale) {
        Loaded current = loaded.get(key);
        if (current != stale) {
            return current;
        }
        Loaded fresh = new Loaded(stale.path(), calls.load(stale.path()));
        loaded.put(key, fresh);
        return fresh;
    }
}
