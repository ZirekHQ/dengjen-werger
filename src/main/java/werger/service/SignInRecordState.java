package werger.service;

/** Whether the sign-in record of a deleted account is gone from the provider. */
public enum SignInRecordState {
    REMOVED,
    /** Still at the provider; the server keeps trying. */
    PENDING
}
