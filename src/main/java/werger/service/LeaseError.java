package werger.service;

/** Why no item was leased. */
public sealed interface LeaseError {
    /** The account was deleted after the request signed in. */
    record AccountDeleted() implements LeaseError {}
}
