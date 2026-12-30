package werger.adapters.github;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import werger.ports.Result;
import werger.ports.SourceError;

/**
 * One file proposed through the one open pull request of a branch Werger owns: each new proposal is one commit on top of
 * the base revision it was built from, and the branch is moved straight to it, so an edit pushed to the branch by hand
 * is replaced by the next proposal that changes the file.
 */
record GitHubProposal(String branch, String path, String title) {
    // Each of these can clear by itself: 408 a timeout, 409 a lost race with another write to the branch, after which
    // the next run starts again from the base, and 429 too many requests.
    private static final Set<HttpStatusCode> RETRYABLE_4XX =
            Set.of(HttpStatus.REQUEST_TIMEOUT, HttpStatus.CONFLICT, HttpStatus.TOO_MANY_REQUESTS);

    /**
     * Commits {@code content} if the open proposal differs, then opens the pull request into {@code base} or refreshes
     * the open one.
     */
    URI send(GitHubClient github, String base, String revision, String content, String description) {
        return send(github, base, revision, content, description, () -> true);
    }

    /** {@link #send} under a lock: it asks {@code held} before each change. */
    URI send(
            GitHubClient github,
            String base,
            String revision,
            String content,
            String description,
            BooleanSupplier held) {
        Optional<GitHubClient.Pull> open = github.openPull(branch);
        if (!open.map(pull -> holds(github, pull, revision, content)).orElse(false)) {
            // Never point the branch at the base itself: GitHub closes an open pull request that has no commits left.
            Runnable beforeWrite = () -> require(held);
            String commit = github.commitFile(revision, path, content, title, beforeWrite);
            github.pointBranch(branch, commit, beforeWrite);
        }
        require(held);
        return open.map(pull -> update(github, pull, base, description))
                .orElseGet(() ->
                        github.createPull(title, branch, base, description).htmlUrl());
    }

    private static URI update(GitHubClient github, GitHubClient.Pull pull, String base, String description) {
        // A commit pushed after a merge is in no pull request; the next run opens one for it.
        if (!github.updatePull(pull.number(), base, description)) {
            throw new PullClosed();
        }
        return pull.htmlUrl();
    }

    /** Stops the call under {@link #attempt} before its next change, once {@code held} answers false. */
    static void require(BooleanSupplier held) {
        if (!held.getAsBoolean()) {
            throw new LockLost();
        }
    }

    private static final class LockLost extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class PullClosed extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    // An unchanged file needs no commit, which would only start the repository's CI again. It counts as unchanged only
    // on the same parent: on an older one, a merge could keep a base line that this content replaces.
    private boolean holds(GitHubClient github, GitHubClient.Pull pull, String revision, String content) {
        return github.parentOf(pull.head().sha()).equals(Optional.of(revision))
                && github.findFile(path, branch).equals(Optional.of(content));
    }

    /** Runs {@code call}, turning a failed request into a {@link SourceError}. */
    static <A> Result<SourceError, A> attempt(Supplier<A> call) {
        try {
            return Result.ok(call.get());
        } catch (LockLost _) {
            return Result.err(new SourceError.Transient("the publish lock was lost"));
        } catch (PullClosed _) {
            return Result.err(new SourceError.Transient("the pull request was closed during the run"));
        } catch (RestClientResponseException e) {
            return Result.err(toError(e));
        } catch (RestClientException e) {
            return Result.err(new SourceError.Transient(String.valueOf(e.getMessage())));
        }
    }

    /** 4xx means GitHub refused this request (a bad token, a protected branch), except the codes that clear on retry. */
    private static SourceError toError(RestClientResponseException e) {
        return e.getStatusCode().is4xxClientError() && !RETRYABLE_4XX.contains(e.getStatusCode()) && !rateLimited(e)
                ? new SourceError.Rejected("GitHub rejected the request: " + e.getStatusCode())
                : new SourceError.Transient("GitHub returned " + e.getStatusCode());
    }

    /**
     * GitHub answers a spent rate limit with 403 as well as 429. A primary limit shows in the headers; a secondary one
     * can come with neither header, and then only its message says so. Erring towards transient costs one retry, while
     * a wrong refusal would stop publishing.
     */
    private static boolean rateLimited(RestClientResponseException e) {
        HttpHeaders headers = Optional.ofNullable(e.getResponseHeaders()).orElseGet(HttpHeaders::new);
        return "0".equals(headers.getFirst("X-RateLimit-Remaining"))
                || headers.containsHeader(HttpHeaders.RETRY_AFTER)
                || e.getResponseBodyAsString().toLowerCase(Locale.ROOT).contains("rate limit");
    }
}
