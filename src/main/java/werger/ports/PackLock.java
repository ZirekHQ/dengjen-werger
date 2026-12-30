package werger.ports;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Lets one server at a time work on a language's pack. */
public interface PackLock {
    /**
     * Runs {@code work} while holding the lock of {@code language}, and releases it when the work ends or fails. What
     * {@code work} stores does not depend on the lock. The lock can be lost before the work ends, so the work gets a
     * question to ask: whether it still holds the lock.
     *
     * @return what {@code work} returns; empty, without running it, when the lock stayed taken
     */
    <T> Optional<T> holding(String language, Function<BooleanSupplier, T> work);
}
