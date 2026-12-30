package werger.ports;

import java.net.URI;
import java.util.Optional;
import java.util.function.BooleanSupplier;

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

    /** The file {@code name} in the directory of {@code pack}'s file, at the same commit. */
    Result<SourceError, Snapshot> beside(Snapshot pack, String name);

    /**
     * Proposes {@code content} as the file at {@code base}'s path: updates the open pull request for the language, or
     * opens one, and answers its page. Before each change to the repository it asks {@code held}; once that answers
     * false it changes nothing more and answers {@link SourceError.Transient}.
     */
    Result<SourceError, URI> propose(
            String language, Snapshot base, String content, String description, BooleanSupplier held);

    /** Closes the open pull request for the language, if there is one, on the same condition. */
    Result<SourceError, Void> withdraw(String language, BooleanSupplier held);
}
