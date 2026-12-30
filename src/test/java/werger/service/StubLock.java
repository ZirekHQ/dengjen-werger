package werger.service;

import java.util.Optional;
import java.util.function.Supplier;
import werger.ports.PackLock;

/** A lock that is free unless {@code taken} says another server holds it. */
final class StubLock implements PackLock {
    boolean taken;

    @Override
    public <T> Optional<T> holding(String language, Supplier<T> work) {
        return taken ? Optional.empty() : Optional.of(work.get());
    }
}
