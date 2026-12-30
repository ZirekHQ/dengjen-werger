package werger.service;

import java.net.URI;
import java.util.List;
import java.util.UUID;

/** What one run of {@link PackPublisher} did for a language. */
public sealed interface PackPublication {
    /** The pack on the default branch already holds what Werger would write. */
    record UpToDate() implements PackPublication {}

    /** The pack has no spelling yet, and eDeng refuses a pack without a rule. Nothing is proposed. */
    record NoSpelling() implements PackPublication {}

    /**
     * A pull request proposes the pack.
     *
     * @param pullRequest its page
     * @param entries the entries in it that have not landed yet
     */
    record Proposed(URI pullRequest, List<UUID> entries) implements PackPublication {}

    /**
     * The file holds something Werger did not write. The file was not changed, and Werger's open pull request, if any,
     * was closed.
     *
     * @param file its path
     */
    record Foreign(String file) implements PackPublication {}

    /** Another server held the language's lock for the whole wait, so this run did nothing. */
    record Busy() implements PackPublication {}
}
