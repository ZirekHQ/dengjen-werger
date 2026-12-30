package werger.adapters.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

/** The few calls of GitHub's REST API that a pull request on one repository needs. */
public class GitHubClient {
    private static final String API = "https://api.github.com/repos/";
    private static final MediaType JSON = MediaType.parseMediaType("application/vnd.github+json");
    private static final MediaType RAW = MediaType.parseMediaType("application/vnd.github.raw+json");
    private static final int UNPROCESSABLE = 422;

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Ref(GitObject object) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GitObject(String sha) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Commit(GitObject tree, List<GitObject> parents) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Pull(long number, @JsonProperty("html_url") URI htmlUrl, GitObject head) {}

    private record PullState(String state) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Created(String sha) {}

    private final RestClient http;
    private final Supplier<String> token;
    private final String owner;
    private final String repo;

    /** A client for {@code owner/repo} that signs every request with {@code token}. */
    public GitHubClient(RestClient http, String token, String owner, String repo) {
        this(http, () -> token, owner, repo);
    }

    /** {@code token} is asked for on every call, so a short-lived one such as a GitHub App's can be renewed. */
    public GitHubClient(RestClient http, Supplier<String> token, String owner, String repo) {
        this.http = http;
        this.token = token;
        this.owner = owner;
        this.repo = repo;
    }

    /** The URL of {@code path} under this repository's API. */
    private UriComponentsBuilder at(String path) {
        return UriComponentsBuilder.fromUriString(API + owner + "/" + repo + "/" + path);
    }

    /** Signs a request and asks for API version 2022-11-28 in the {@code accept} format. */
    private void headers(HttpHeaders headers, MediaType accept) {
        headers.setBearerAuth(token.get());
        headers.setAccept(List.of(accept));
        headers.set("X-GitHub-Api-Version", "2022-11-28");
    }

    /** Decoded as UTF-8 whatever the response says: a String body without a charset would be read as ISO-8859-1. */
    public String rawFile(String path, String ref) {
        byte[] body = http.get()
                .uri(at("contents/" + path).queryParam("ref", ref).build().toUri())
                .headers(h -> headers(h, RAW))
                .retrieve()
                .body(byte[].class);
        return body == null ? "" : new String(body, StandardCharsets.UTF_8);
    }

    /** Like {@link #rawFile}, but empty when {@code ref} has no file at {@code path}. */
    public Optional<String> findFile(String path, String ref) {
        try {
            return Optional.of(rawFile(path, ref));
        } catch (HttpClientErrorException.NotFound _) {
            return Optional.empty();
        }
    }

    /** The commit {@code branch} points at. */
    public String branchSha(String branch) {
        Ref ref = http.get()
                .uri(at("git/ref/heads/" + branch).build().toUri())
                .headers(h -> headers(h, JSON))
                .retrieve()
                .body(Ref.class);
        return Objects.requireNonNull(ref).object().sha();
    }

    /**
     * Points {@code branch} at {@code sha}, creating it if it is missing and dropping any commits only it had.
     * {@code beforeWrite} runs before each request that writes and stops the call by throwing.
     */
    public void pointBranch(String branch, String sha, Runnable beforeWrite) {
        beforeWrite.run();
        try {
            send(HttpMethod.POST, at("git/refs").build().toUri(), Map.of("ref", "refs/heads/" + branch, "sha", sha));
        } catch (HttpClientErrorException e) {
            // GitHub answers 422 when the branch already exists; anything else is a real failure.
            if (e.getStatusCode().value() != 422) {
                throw e;
            }
            beforeWrite.run();
            send(HttpMethod.PATCH, at("git/refs/heads/" + branch).build().toUri(), Map.of("sha", sha, "force", true));
        }
    }

    /**
     * Creates a commit whose only parent is {@code parent} and whose tree is the parent's with {@code path} set to
     * {@code content}, and returns its SHA. No branch moves until {@link #pointBranch} points one at it.
     * {@code beforeWrite} runs before each request that writes and stops the call by throwing.
     */
    public String commitFile(String parent, String path, String content, String message, Runnable beforeWrite) {
        Commit commit = commit(parent);
        beforeWrite.run();
        String tree = create(
                "git/trees",
                Map.of(
                        "base_tree",
                        commit.tree().sha(),
                        "tree",
                        List.of(Map.of("path", path, "mode", "100644", "type", "blob", "content", content))));
        beforeWrite.run();
        return create("git/commits", Map.of("message", message, "tree", tree, "parents", List.of(parent)));
    }

    /** The first parent of commit {@code sha}, or empty for a root commit. */
    public Optional<String> parentOf(String sha) {
        return commit(sha).parents().stream().findFirst().map(GitObject::sha);
    }

    /** The open pull request from {@code branch} in this repository, if there is one. */
    public Optional<Pull> openPull(String branch) {
        List<Pull> pulls = http.get()
                .uri(at("pulls")
                        .queryParam("head", owner + ":" + branch)
                        .queryParam("state", "open")
                        .build()
                        .toUri())
                .headers(h -> headers(h, JSON))
                .retrieve()
                .body(new ParameterizedTypeReference<List<Pull>>() {});
        return pulls == null ? Optional.empty() : pulls.stream().findFirst();
    }

    /** Opens a pull request from {@code branch} into {@code base}. */
    public Pull createPull(String title, String branch, String base, String body) {
        Pull pull = http.post()
                .uri(at("pulls").build().toUri())
                .headers(h -> headers(h, JSON))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("title", title, "head", branch, "base", base, "body", body))
                .retrieve()
                .body(Pull.class);
        return Objects.requireNonNull(pull);
    }

    /**
     * Replaces the description of pull request {@code number} and points it back at {@code base}, in case someone
     * retargeted it: one call, so the pull request never says one thing while targeting another branch.
     *
     * @return whether the pull request is still open; one merged or closed meanwhile takes the change too
     */
    public boolean updatePull(long number, String base, String body) {
        URI pull = at("pulls/" + number).build().toUri();
        try {
            return isOpen(http.patch()
                    .uri(pull)
                    .headers(h -> headers(h, JSON))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("base", base, "body", body))
                    .retrieve()
                    .body(PullState.class));
        } catch (RestClientResponseException refused) {
            // GitHub may refuse to set the base of a pull request that is no longer open.
            if (refused.getStatusCode().value() != UNPROCESSABLE || isOpen(state(pull))) {
                throw refused;
            }
            return false;
        }
    }

    private PullState state(URI pull) {
        return http.get().uri(pull).headers(h -> headers(h, JSON)).retrieve().body(PullState.class);
    }

    private static boolean isOpen(PullState pull) {
        return Optional.ofNullable(pull)
                .map(answer -> !"closed".equals(answer.state()))
                .orElse(true);
    }

    /** Closes pull request {@code number} and leaves its branch. */
    public void closePull(long number) {
        send(HttpMethod.PATCH, at("pulls/" + number).build().toUri(), Map.of("state", "closed"));
    }

    /** Reads commit {@code sha}. */
    private Commit commit(String sha) {
        Commit commit = http.get()
                .uri(at("git/commits/" + sha).build().toUri())
                .headers(h -> headers(h, JSON))
                .retrieve()
                .body(Commit.class);
        return Objects.requireNonNull(commit);
    }

    /** POSTs {@code body} to {@code path} and returns the SHA of the Git object GitHub created. */
    private String create(String path, Map<String, Object> body) {
        Created created = http.post()
                .uri(at(path).build().toUri())
                .headers(h -> headers(h, JSON))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Created.class);
        return Objects.requireNonNull(created).sha();
    }

    /** Sends {@code body} as JSON and ignores the response body. */
    private void send(HttpMethod method, URI uri, Map<String, Object> body) {
        http.method(method)
                .uri(uri)
                .headers(h -> headers(h, JSON))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }
}
