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
    public Result<SynthesisError, Optional<BaseVoice>> voice(String key) {
        if (voicesDir.isEmpty()) {
            return noDirectory();
        }
        try {
            return Result.ok(installed(key).flatMap(this::catalogued));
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
        Optional<Loaded> fresh;
        try {
            fresh = reload(key, stale);
        } catch (StatusRuntimeException e) {
            return unavailable(e.getStatus());
        }
        return fresh.map(voice -> speakOnce(voice, phonemes)).orElseGet(() -> unavailable(Status.NOT_FOUND));
    }

    private Result<SynthesisError, Speech> speakOnce(Loaded voice, String phonemes) {
        try {
            return Result.ok(speakWith(voice, phonemes));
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
        return Optional.ofNullable(loaded.get(key)).or(() -> installed(key).flatMap(this::loadedOnce));
    }

    private Optional<DengjenProto.Installed> installed(String key) {
        return installed().stream().filter(voice -> voice.key().equals(key)).findFirst();
    }

    private Optional<Loaded> loadedOnce(DengjenProto.Installed installed) {
        return Optional.ofNullable(loaded.get(installed.key())).or(() -> load(installed));
    }

    private synchronized Optional<Loaded> load(DengjenProto.Installed installed) {
        String key = installed.key();
        String path = String.join("/", voicesDir, installed.modelType(), key, key + ".onnx.json");
        try {
            Loaded found = Optional.ofNullable(loaded.get(key)).orElseGet(() -> loadFrom(path));
            loaded.put(key, found);
            return Optional.of(found);
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.NOT_FOUND) {
                throw e;
            }
            return unloadable(key, path, e.getStatus());
        }
    }

    private Optional<Loaded> unloadable(String key, String path, Status status) {
        String detail = DengjenGrpcSynthesizer.detail(status);
        LOG.warn("the engine cannot load the installed voice {} from {}: {}", key, path, detail);
        return Optional.empty();
    }

    // Another request may have loaded the voice again, or dropped it, while this one waited.
    private synchronized Optional<Loaded> reload(String key, Loaded stale) {
        Optional<Loaded> current = Optional.ofNullable(loaded.get(key));
        if (current.filter(voice -> voice == stale).isEmpty()) {
            return current;
        }
        return Optional.of(replace(key, stale.path()));
    }

    private Loaded replace(String key, String path) {
        try {
            Loaded fresh = loadFrom(path);
            loaded.put(key, fresh);
            return fresh;
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                loaded.remove(key);
            }
            throw e;
        }
    }

    private Loaded loadFrom(String path) {
        return new Loaded(path, calls.load(path));
    }
}
