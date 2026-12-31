package werger.service;

import java.util.UUID;

/** Why a change to a volunteer's pack was refused. */
public sealed interface EntryError {
    /**
     * Another entry or language holds the key, the entry has landed, changed or been reviewed meanwhile, or is of
     * another kind.
     */
    record Conflict() implements EntryError {}

    /**
     * A text holds an email address, which nothing public may carry.
     *
     * @param field the request field that holds it
     */
    record EmailAddress(String field) implements EntryError {}

    /**
     * A rejection would give a landed entry its status back, but the entry {@code holder} holds that landed entry's key.
     */
    record KeyTaken(UUID holder) implements EntryError {}

    /** The user is not a speaker of the language, and the call needs one. A maintainer may still add entries. */
    record NotASpeaker() implements EntryError {}

    /** The account stopped being active after the request signed in. */
    record NotActive() implements EntryError {}

    /** The account was deleted after the request signed in. */
    record AccountDeleted() implements EntryError {}

    record NotFound() implements EntryError {}

    record NotMaintainer() implements EntryError {}

    record NotYours() implements EntryError {}

    /** eDeng could not be fully checked for a merge, so the entry was not withdrawn. The call can be tried again. */
    record PackUnchecked() implements EntryError {}

    /** A file of eDeng that a maintainer edited still holds the entry, so it was not withdrawn. */
    record HeldByHand() implements EntryError {}

    /** Nobody reviews an entry they submitted, or one that replaced such an entry, directly or through others. */
    record OwnEntry() implements EntryError {}

    record TermsMissing() implements EntryError {}

    /** A speaker rejected the entry, and nobody has judged it since, so one maintainer alone cannot confirm it. */
    record RejectedBySpeaker() implements EntryError {}
}
