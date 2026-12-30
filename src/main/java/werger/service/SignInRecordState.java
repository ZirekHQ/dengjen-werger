package werger.service;

/** What is left of the sign-in record of a deleted account. */
public enum SignInRecordState {
    REMOVED,
    /** Still at the provider; the server keeps trying. */
    PENDING
}
