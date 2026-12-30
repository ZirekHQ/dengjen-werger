package werger.service;

public sealed interface SignInError {
    /** The person deleted their account after this sign-in, so only a new sign-in may create another one. */
    record SignedInBeforeDeletion() implements SignInError {}
}
