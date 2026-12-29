package werger.domain;

/** A pack entry together with where it stands in review. {@code oneSpeaker} says that one speaker alone confirmed it. */
public record EntryView(PackEntry entry, PackEntryStatus status, boolean oneSpeaker) {
    /** An entry without the mark. */
    public EntryView(PackEntry entry, PackEntryStatus status) {
        this(entry, status, false);
    }
}
