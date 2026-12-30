package werger.service;

public sealed interface SignInError {
    /** The subject has deleted an account, so it never gets another one. */
    record DeletedSubject() implements SignInError {}
}
