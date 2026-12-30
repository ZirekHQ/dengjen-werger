package werger.service;

public sealed interface ReviewError {
    record OwnSubmission() implements ReviewError {}

    record AlreadyDecided() implements ReviewError {}

    /** The reviewer's account was deleted after the request signed in. */
    record AccountDeleted() implements ReviewError {}
}
