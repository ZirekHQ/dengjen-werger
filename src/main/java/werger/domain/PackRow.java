package werger.domain;

import java.util.Optional;
import java.util.UUID;

/**
 * A stored entry with all that decides whether the pack holds it.
 *
 * @param entry the entry
 * @param state where it stands in review and whether it has landed
 * @param replaces the landed entry it stands in for
 * @param supersededFrom the status a superseded entry had
 */
public record PackRow(
        PackEntry entry, ReviewState state, Optional<UUID> replaces, Optional<PackEntryStatus> supersededFrom) {}
