package werger.service;

/** Why a change to a volunteer's pack was refused. */
public sealed interface EntryError {
    /** Another entry or language holds the key, or the entry has landed or changed meanwhile. */
    record Conflict() implements EntryError {}

    record NotFound() implements EntryError {}

    record NotYours() implements EntryError {}

    record TermsMissing() implements EntryError {}
}
