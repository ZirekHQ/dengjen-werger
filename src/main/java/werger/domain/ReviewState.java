package werger.domain;

import java.util.Optional;
import java.util.UUID;

/**
 * Where an entry stands in review.
 *
 * @param status the status
 * @param overriddenBy the maintainer who confirmed it alone; present exactly while it carries the "one speaker" mark
 * @param round the review round
 * @param landed whether the entry is in the pack
 */
public record ReviewState(PackEntryStatus status, Optional<UUID> overriddenBy, int round, boolean landed) {
    public boolean oneSpeaker() {
        return overriddenBy.isPresent();
    }

    /** The same round with another status and without the mark. */
    public ReviewState decided(PackEntryStatus next) {
        return new ReviewState(next, Optional.empty(), round, landed);
    }

    /** Waiting again, in a new round. */
    public ReviewState reopened() {
        return new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), round + 1, landed);
    }
}
