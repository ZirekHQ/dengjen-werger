package werger.adapters.github;

import java.net.URI;
import werger.ports.LexiconTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * Keeps one pull request open on dengjen per language, from the branch {@code werger/lexicon-<language>}, which Werger
 * owns.
 */
public class GitHubLexiconTarget implements LexiconTarget {
    private final GitHubClient github;
    private final String base;

    /** Proposes changes through {@code github} against the branch {@code base}. */
    public GitHubLexiconTarget(GitHubClient github, String base) {
        this.github = github;
        this.base = base;
    }

    /** Where dengjen keeps the lexicon for {@code language}. */
    static String path(String language) {
        return "crates/text/kurmanji-phonemizer/lexicon/" + language + ".tsv";
    }

    /** The branch Werger owns for {@code language}'s proposal. */
    static String branch(String language) {
        return "werger/lexicon-" + language;
    }

    @Override
    public Result<SourceError, Snapshot> current(String language) {
        return GitHubProposal.attempt(() -> {
            // Read at a commit, not the branch name, so the content and the revision cannot come from different
            // commits.
            String revision = github.branchSha(base);
            return new Snapshot(github.rawFile(path(language), revision), revision);
        });
    }

    @Override
    public Result<SourceError, URI> propose(String language, Snapshot snapshot, String content, String description) {
        GitHubProposal proposal = new GitHubProposal(branch(language), path(language), title(language));
        return GitHubProposal.attempt(() -> proposal.send(github, base, snapshot.revision(), content, description));
    }

    /** The commit message and pull request title for {@code language}. */
    private static String title(String language) {
        return "feat(lexicon): add pronunciation fixes from native speakers (" + language + ")";
    }
}
