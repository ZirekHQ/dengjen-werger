package werger.domain;

/** A pack entry together with where it stands in review. */
public record EntryView(PackEntry entry, PackEntryStatus status) {}
