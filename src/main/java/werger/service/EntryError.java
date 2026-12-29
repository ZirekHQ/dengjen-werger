package werger.service;

/** Why a change to a volunteer's pack was refused. */
public sealed interface EntryError {
    /** Another entry or language holds the key, the entry has landed or changed meanwhile, or is of another kind. */
    record Conflict() implements EntryError {}

    /** The language has speakers, and the user is neither one of them nor a maintainer. */
    record NotASpeaker() implements EntryError {}

    /** The account stopped being active after the request signed in. */
    record NotActive() implements EntryError {}

    record NotFound() implements EntryError {}

    record NotYours() implements EntryError {}

    record TermsMissing() implements EntryError {}
}
