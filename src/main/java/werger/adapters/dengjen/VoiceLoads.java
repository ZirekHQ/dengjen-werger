package werger.adapters.dengjen;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import werger.ports.Result;

/**
 * The loaded voices, the loads that run and the loads that failed. A voice is loaded by one request at a time, and no
 * request waits longer than its own time limit.
 */
final class VoiceLoads {
    static final Duration RETRY_PAUSE = Duration.ofMinutes(1);
    private static final Logger LOG = LoggerFactory.getLogger(VoiceLoads.class);

    private final DengjenCalls calls;
    private final LongSupplier ticker;
    private final Map<String, Loaded> loaded = new HashMap<>();
    private final Map<String, Failure> failures = new HashMap<>();
    private final Map<String, CompletableFuture<Result<Status, Loaded>>> running = new HashMap<>();

    record Loaded(String path, DengjenProto.Voice voice) {}

    private record Failure(long at, Status status) {}

    private record Wanted(String key, String path, Optional<Loaded> stale, boolean pauses) {}

    private sealed interface Claim {}

    private record Known(Result<Status, Loaded> result) implements Claim {}

    private record Join(CompletableFuture<Result<Status, Loaded>> load) implements Claim {}

    private record Lead(CompletableFuture<Result<Status, Loaded>> load) implements Claim {}

    VoiceLoads(DengjenCalls calls, LongSupplier ticker) {
        this.calls = calls;
        this.ticker = ticker;
    }

    synchronized Optional<Loaded> loaded(String key) {
        return Optional.ofNullable(loaded.get(key));
    }

    /** For a list: a voice that failed less than {@link #RETRY_PAUSE} ago is not tried. */
    Result<Status, Loaded> listed(String key, String path, RequestTime time) {
        return load(new Wanted(key, path, Optional.empty(), true), time);
    }

    /** For a request for this one voice: it is tried also after a failure. */
    Result<Status, Loaded> asked(String key, String path, RequestTime time) {
        return load(new Wanted(key, path, Optional.empty(), false), time);
    }

    /** Loads again a voice that the engine forgot. */
    Result<Status, Loaded> again(String key, Loaded stale, RequestTime time) {
        return load(new Wanted(key, stale.path(), Optional.of(stale), false), time);
    }

    private Result<Status, Loaded> load(Wanted wanted, RequestTime time) {
        return switch (claim(wanted)) {
            case Known(var result) -> result;
            case Join(var other) -> join(wanted, other, time);
            case Lead(var own) -> lead(wanted, own, time);
        };
    }

    private synchronized Claim claim(Wanted wanted) {
        return loaded(wanted.key())
                // Identity: the reloaded descriptor is equal to the forgotten one.
                .filter(voice -> wanted.stale().stream().noneMatch(stale -> stale == voice))
                .<Claim>map(voice -> new Known(Result.ok(voice)))
                .or(() -> remembered(wanted).map(status -> new Known(Result.err(status))))
                .or(() -> Optional.ofNullable(running.get(wanted.key())).map(Join::new))
                .orElseGet(() -> start(wanted.key()));
    }

    // While another request retries the voice, the failure stays the answer after its pause too.
    private Optional<Status> remembered(Wanted wanted) {
        return Optional.ofNullable(failures.get(wanted.key()))
                .filter(_ -> wanted.pauses())
                .filter(failure ->
                        running.containsKey(wanted.key()) || ticker.getAsLong() - failure.at() < RETRY_PAUSE.toNanos())
                .map(Failure::status);
    }

    private Claim start(String key) {
        CompletableFuture<Result<Status, Loaded>> load = new CompletableFuture<>();
        running.put(key, load);
        return new Lead(load);
    }

    private Result<Status, Loaded> join(
            Wanted wanted, CompletableFuture<Result<Status, Loaded>> other, RequestTime time) {
        time.spend();
        try {
            Result<Status, Loaded> result = other.get(time.left().toNanos(), TimeUnit.NANOSECONDS);
            return endedWithItsRequest(result) && !time.over() ? load(wanted, time) : result;
        } catch (TimeoutException _) {
            return Result.err(Status.DEADLINE_EXCEEDED.withDescription("another request is still loading the voice"));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return Result.err(Status.CANCELLED.withDescription("interrupted while the voice was loading"));
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    // The other request's limit or interrupt ended its load, which says nothing to this request.
    private static boolean endedWithItsRequest(Result<Status, Loaded> result) {
        return result.fold(
                status ->
                        status.getCode() == Status.Code.DEADLINE_EXCEEDED || status.getCode() == Status.Code.CANCELLED,
                _ -> false);
    }

    private Result<Status, Loaded> lead(
            Wanted wanted, CompletableFuture<Result<Status, Loaded>> own, RequestTime time) {
        Result<Status, Loaded> result = Result.err(Status.CANCELLED);
        try {
            result = attempt(wanted, time);
            return result;
        } finally {
            release(wanted.key());
            own.complete(result);
        }
    }

    private synchronized void release(String key) {
        running.remove(key);
    }

    private Result<Status, Loaded> attempt(Wanted wanted, RequestTime time) {
        if (time.over()) {
            return Result.err(Status.DEADLINE_EXCEEDED.withDescription("no time was left to load the voice"));
        }
        boolean enough = time.halfIsLeft();
        try {
            Loaded found = new Loaded(wanted.path(), calls.load(wanted.path(), time.left()));
            time.spend();
            succeeded(wanted.key(), found);
            return Result.ok(found);
        } catch (StatusRuntimeException e) {
            boolean first = !faultOfTheEngine(e.getStatus()) && time.spend();
            failed(wanted, e.getStatus(), first && enough);
            return Result.err(e.getStatus());
        }
    }

    private synchronized void succeeded(String key, Loaded found) {
        loaded.put(key, found);
        failures.remove(key);
    }

    // Logs outside the monitor: a blocked appender must not block the other requests.
    private void failed(Wanted wanted, Status status, boolean fairTime) {
        String detail = DengjenGrpcSynthesizer.detail(status);
        LOG.warn("the engine cannot load the installed voice {} from {}: {}", wanted.key(), wanted.path(), detail);
        remember(wanted, status, fairTime);
    }

    private synchronized void remember(Wanted wanted, Status status, boolean fairTime) {
        if (status.getCode() == Status.Code.NOT_FOUND) {
            loaded.remove(wanted.key());
        }
        if (faultOfTheVoice(status, fairTime)) {
            failures.put(wanted.key(), new Failure(ticker.getAsLong(), status));
        }
    }

    // Fair time: no other voice used the request's time before, and at least half of the limit was left.
    private static boolean faultOfTheVoice(Status status, boolean fairTime) {
        return !faultOfTheEngine(status) && (status.getCode() != Status.Code.DEADLINE_EXCEEDED || fairTime);
    }

    // RESOURCE_EXHAUSTED: the engine has no free slot, or already holds its maximum number of voices.
    private static boolean faultOfTheEngine(Status status) {
        return switch (status.getCode()) {
            case UNAVAILABLE, UNAUTHENTICATED, UNIMPLEMENTED, CANCELLED, RESOURCE_EXHAUSTED -> true;
            default -> false;
        };
    }
}
