package werger.ports;

import java.util.Optional;
import java.util.function.Supplier;

/** Lets one server at a time work on a language's pack. */
public interface PackLock {
    /**
     * Runs {@code work} while holding the lock of {@code language}, and releases it when the work ends or fails. What
     * {@code work} stores does not depend on the lock.
     *
     * @return what {@code work} returns; empty, without running it, when the lock stayed taken
     */
    <T> Optional<T> holding(String language, Supplier<T> work);
}
