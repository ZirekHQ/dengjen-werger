package werger.domain;

import java.util.Optional;

/**
 * A pack entry together with where it stands in review. {@code oneSpeaker} says that one speaker alone confirmed it;
 * {@code holder} is present when the entry is left out of the pack.
 */
public record EntryView(PackEntry entry, PackEntryStatus status, boolean oneSpeaker, Optional<Holder> holder) {
    /** The spelling that has the line this entry also needs. */
    public record Holder(String letters, String exampleWritten) {}

    /** An entry that is not left out. */
    public EntryView(PackEntry entry, PackEntryStatus status, boolean oneSpeaker) {
        this(entry, status, oneSpeaker, Optional.empty());
    }

    /** An entry without the mark. */
    public EntryView(PackEntry entry, PackEntryStatus status) {
        this(entry, status, false);
    }

    /** This entry, left out in favor of {@code other}. */
    public EntryView leftOutFor(Holder other) {
        return new EntryView(entry, status, oneSpeaker, Optional.of(other));
    }
}
