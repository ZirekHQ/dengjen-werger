package werger.service;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Lets one landing check run at a time on this server, in the order asked. A call that waits takes nothing from the
 * database. It answers false when its turn does not come within the bound, or when it is interrupted, and then keeps the
 * interrupt flag.
 */
public class OneAtATimeLandingCheck implements LandingCheck {
    private final LandingCheck check;
    private final Duration bound;
    private final Semaphore turn = new Semaphore(1, true);

    /**
     * Guards {@code check}.
     *
     * @param check the check that takes database connections
     * @param bound how long a call waits for its turn
     */
    public OneAtATimeLandingCheck(LandingCheck check, Duration bound) {
        this.check = check;
        this.bound = bound;
    }

    @Override
    public boolean recordLanded(String language) {
        if (!tookTurn()) {
            return false;
        }
        try {
            return check.recordLanded(language);
        } finally {
            turn.release();
        }
    }

    private boolean tookTurn() {
        try {
            return turn.tryAcquire(bound.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
