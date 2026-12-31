package werger.service;

import java.util.Optional;
import werger.domain.PackEntry;

/** Looks for an entry in the files of eDeng that a maintainer edited. */
@FunctionalInterface
public interface HandCheck {
    /**
     * Whether a file on eDeng's default branch that no settlement reads holds {@code entry}. A line that a withdrawal of
     * {@code entry} gives back to the landed entry it replaces does not count. Empty when that could not be read.
     */
    Optional<Boolean> holds(PackEntry entry);
}
