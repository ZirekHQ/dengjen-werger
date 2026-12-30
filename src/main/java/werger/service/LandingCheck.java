package werger.service;

/** Brings the stored entries of a language up to date with what eDeng holds. */
@FunctionalInterface
public interface LandingCheck {
    /**
     * Records which entries of {@code language} eDeng's default branch holds. False when that could not be checked or
     * not all of it was recorded.
     */
    boolean recordLanded(String language);
}
