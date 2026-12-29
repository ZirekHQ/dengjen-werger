package werger.domain;

/** Where an entry stands in review: its status, whether one speaker alone confirmed it, and the review round. */
public record ReviewState(PackEntryStatus status, boolean oneSpeaker, int round) {}
