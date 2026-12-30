package werger.service;

public sealed interface SubmitError {
    record NotLeaseHolder() implements SubmitError {}

    /** The account was deleted after the request signed in. */
    record AccountDeleted() implements SubmitError {}
}
