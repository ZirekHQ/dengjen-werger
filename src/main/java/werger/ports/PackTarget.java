package werger.ports;

import java.net.URI;
import java.util.Optional;

/** The repository that holds each language's pack. A change reaches it as a pull request. */
public interface PackTarget {
    /**
     * A language's pack file on the default branch.
     *
     * @param content the file, empty when there is none yet
     * @param revision the commit it was read at
     * @param path where the file is, or is to be
     */
    record Snapshot(Optional<String> content, String revision, String path) {}

    Result<SourceError, Snapshot> current(String language);

    /**
     * Proposes {@code content} as the file at {@code base}'s path: updates the open pull request for the language, or
     * opens one, and answers its page.
     */
    Result<SourceError, URI> propose(String language, Snapshot base, String content, String description);

    /** Closes the open pull request for the language, if there is one. */
    Result<SourceError, Void> withdraw(String language);
}
