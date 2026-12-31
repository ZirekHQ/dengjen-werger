package werger.adapters.dengjen;

import java.time.Duration;
import java.util.function.LongSupplier;

/** The one time limit of one request, used by one thread. */
final class RequestTime {
    private final LongSupplier ticker;
    private final Duration limit;
    private final long end;
    private boolean untouched = true;

    RequestTime(Duration limit, LongSupplier ticker) {
        this.ticker = ticker;
        this.limit = limit;
        this.end = ticker.getAsLong() + limit.toNanos();
    }

    boolean halfIsLeft() {
        return left().multipliedBy(2).compareTo(limit) >= 0;
    }

    Duration left() {
        return Duration.ofNanos(Math.max(0, end - ticker.getAsLong()));
    }

    boolean over() {
        return left().isZero();
    }

    /** Marks time as spent on a voice, and returns whether none had been spent before. */
    boolean spend() {
        boolean first = untouched;
        untouched = false;
        return first;
    }
}
