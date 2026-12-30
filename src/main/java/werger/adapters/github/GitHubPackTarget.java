package werger.adapters.github;

import java.net.URI;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * Keeps one pull request open on eDeng per language, from the branch {@code werger/pack-<language>}, which Werger owns.
 * A language with a crate of its own has its pack there; any other has a draft.
 */
public class GitHubPackTarget implements PackTarget {
    private final GitHubClient github;
    private final String base;

    public GitHubPackTarget(GitHubClient github, String base) {
        this.github = github;
        this.base = base;
    }

    @Override
    public Result<SourceError, Snapshot> current(String language) {
        return GitHubProposal.attempt(() -> read(language));
    }

    private Snapshot read(String language) {
        // Read at a commit, not the branch name, so the content and the revision cannot come from different commits.
        String revision = github.branchSha(base);
        String crate = "crates/edeng-" + language + "/pack/language.toml";
        Optional<String> content = github.findFile(crate, revision);
        if (content.isPresent()) {
            return new Snapshot(content, revision, crate);
        }
        String draft = "drafts/" + language + "/language.toml";
        return new Snapshot(github.findFile(draft, revision), revision, draft);
    }

    @Override
    public Result<SourceError, Snapshot> beside(Snapshot pack, String name) {
        String path = pack.path().substring(0, pack.path().lastIndexOf('/') + 1) + name;
        return GitHubProposal.attempt(
                () -> new Snapshot(github.findFile(path, pack.revision()), pack.revision(), path));
    }

    @Override
    public Result<SourceError, Void> withdraw(String language, BooleanSupplier held) {
        return GitHubProposal.attempt(() -> {
            github.openPull(branch(language)).ifPresent(pull -> {
                GitHubProposal.require(held);
                github.closePull(pull.number());
            });
            return null;
        });
    }

    private static String branch(String language) {
        return "werger/pack-" + language;
    }

    @Override
    public Result<SourceError, URI> propose(
            String language, Snapshot snapshot, String content, String description, BooleanSupplier held) {
        GitHubProposal proposal = new GitHubProposal(
                branch(language),
                snapshot.path(),
                "feat(pack): update the " + language + " pack from Werger volunteers");
        return GitHubProposal.attempt(
                () -> proposal.send(github, base, snapshot.revision(), content, description, held));
    }
}
