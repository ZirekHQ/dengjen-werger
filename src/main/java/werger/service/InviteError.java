package werger.service;

/** Why an invitation was not made or not accepted. */
public sealed interface InviteError {
    /** The link's 14 days are over. */
    record Expired() implements InviteError {}

    /** No link holds this token, or the account of its sender is no longer active. */
    record Unknown() implements InviteError {}

    /** The sender opened their own link. */
    record OwnInvite() implements InviteError {}

    /** Somebody already accepted the link. */
    record Used() implements InviteError {}

    /** Only a speaker of the language invites to it. */
    record NotSpeaker() implements InviteError {}

    record NoSuchLanguage() implements InviteError {}

    /** The speaker already holds {@link InviteService#MAX_OPEN_LINKS} open links to the language. */
    record TooManyLinks() implements InviteError {}

    /** The account stopped being active after the request signed in. */
    record NotActive() implements InviteError {}

    /** The account was deleted after the request signed in. */
    record AccountDeleted() implements InviteError {}
}
