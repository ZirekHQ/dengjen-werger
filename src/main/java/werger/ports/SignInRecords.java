package werger.ports;

/** The sign-in provider's records of people, which hold their email addresses. */
public interface SignInRecords {
    /**
     * Deletes the record of {@code subject} for good. A record that is already gone counts as deleted.
     *
     * @param subject the provider's stable subject
     * @return nothing, or why the record may still exist
     */
    Result<SignInRecordError, Void> delete(String subject);
}
