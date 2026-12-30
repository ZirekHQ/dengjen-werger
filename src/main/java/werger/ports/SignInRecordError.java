package werger.ports;

/** Why a sign-in record may still exist. Neither kind carries the subject or a credential. */
public sealed interface SignInRecordError {
    /** The provider refused the server's key, which no retry fixes until the key changes. */
    record Refused(int status) implements SignInRecordError {}

    record Unavailable(String cause) implements SignInRecordError {}
}
