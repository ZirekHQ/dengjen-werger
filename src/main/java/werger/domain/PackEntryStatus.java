package werger.domain;

public enum PackEntryStatus {
    PENDING_REVIEW,
    APPROVED,
    ONE_SPEAKER,
    REJECTED,
    LANDED,
    SUPERSEDED;

    /** Whether an entry in this status still counts for its language. */
    public boolean live() {
        return switch (this) {
            case PENDING_REVIEW, APPROVED, ONE_SPEAKER, LANDED -> true;
            case REJECTED, SUPERSEDED -> false;
        };
    }
}
