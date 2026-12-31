package werger.adapters.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/** {@link GitHubPackTarget} against a mocked GitHub REST API. */
class GitHubPackTargetTest {
    private static final String REPO = "https://api.github.com/repos/ZirekHQ/eDeng/";
    private static final String CRATE = "crates/edeng-zxx/pack/language.toml";
    private static final String DRAFT = "drafts/zxx/language.toml";
    private static final String BRANCH = "werger/pack-zxx";
    private static final String PULL = """
            [{"number":7,"html_url":"https://github.com/ZirekHQ/eDeng/pull/7","state":"open","head":{"sha":"old-proposal"}}]""";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server =
            MockRestServiceServer.bindTo(builder).build();
    private final GitHubPackTarget target =
            new GitHubPackTarget(new GitHubClient(builder.build(), "test-token", "ZirekHQ", "eDeng"), "main");

    private void expectMain() {
        server.expect(requestTo(REPO + "git/ref/heads/main"))
                .andRespond(withSuccess("{\"object\":{\"sha\":\"main-sha\"}}", MediaType.APPLICATION_JSON));
    }

    private void expectFile(String path, String ref, String content) {
        server.expect(requestTo(REPO + "contents/" + path + "?ref=" + ref))
                .andExpect(header("Accept", "application/vnd.github.raw+json"))
                .andRespond(withSuccess(content.getBytes(StandardCharsets.UTF_8), MediaType.TEXT_PLAIN));
    }

    private void expectNoFile(String path, String ref) {
        server.expect(requestTo(REPO + "contents/" + path + "?ref=" + ref))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));
    }

    private void expectProposal(String path, String content) {
        expectCommit(path, content);
        server.expect(requestTo(REPO + "git/refs"))
                .andExpect(jsonPath("$.ref").value("refs/heads/" + BRANCH))
                .andRespond(withStatus(HttpStatus.CREATED));
    }

    private void expectCommit(String path, String content) {
        server.expect(requestTo(REPO + "git/commits/main-sha"))
                .andRespond(withSuccess(
                        "{\"sha\":\"main-sha\",\"tree\":{\"sha\":\"main-tree\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(REPO + "git/trees"))
                .andExpect(jsonPath("$.tree[0].path").value(path))
                .andExpect(jsonPath("$.tree[0].content").value(content))
                .andRespond(withSuccess("{\"sha\":\"new-tree\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(REPO + "git/commits"))
                .andExpect(jsonPath("$.message").value("feat(pack): update the zxx pack from Werger volunteers"))
                .andRespond(withSuccess("{\"sha\":\"proposal-sha\"}", MediaType.APPLICATION_JSON));
    }

    private void expectOpenPulls(String json) {
        server.expect(requestTo(REPO + "pulls?head=ZirekHQ:" + BRANCH + "&state=open"))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    @Test
    void new_language_goes_to_the_drafts_folder() {
        expectMain();
        expectNoFile(CRATE, "main-sha");
        expectNoFile(DRAFT, "main-sha");

        assertThat(target.current("zxx"))
                .isEqualTo(Result.ok(new PackTarget.Snapshot(Optional.empty(), "main-sha", DRAFT)));
        server.verify();
    }

    @Test
    void language_with_a_crate_goes_to_its_pack() {
        expectMain();
        expectFile(CRATE, "main-sha", "schema = 1\n");

        assertThat(target.current("zxx"))
                .isEqualTo(Result.ok(new PackTarget.Snapshot(Optional.of("schema = 1\n"), "main-sha", CRATE)));
        server.verify();
    }

    @Test
    void a_draft_already_on_main_is_read() {
        expectMain();
        expectNoFile(CRATE, "main-sha");
        expectFile(DRAFT, "main-sha", "schema = 1\n");

        assertThat(target.current("zxx"))
                .isEqualTo(Result.ok(new PackTarget.Snapshot(Optional.of("schema = 1\n"), "main-sha", DRAFT)));
        server.verify();
    }

    @Test
    void a_proposal_commits_the_file_on_the_language_branch_and_opens_a_pull_request() {
        expectOpenPulls("[]");
        expectProposal(DRAFT, "pack");
        server.expect(requestTo(REPO + "pulls"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.head").value(BRANCH))
                .andExpect(jsonPath("$.base").value("main"))
                .andExpect(jsonPath("$.body").value("the body"))
                .andRespond(withSuccess(
                        "{\"number\":8,\"html_url\":\"https://github.com/ZirekHQ/eDeng/pull/8\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(propose(Optional.empty(), DRAFT, () -> true))
                .isEqualTo(Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/8")));
        server.verify();
    }

    @Test
    void after_a_pull_request_was_closed_unmerged_its_branch_is_moved_and_a_new_one_opened() {
        expectOpenPulls("[]");
        expectCommit(DRAFT, "pack");
        server.expect(requestTo(REPO + "git/refs")).andRespond(withStatus(HttpStatusCode.valueOf(422)));
        server.expect(requestTo(REPO + "git/refs/heads/" + BRANCH))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(jsonPath("$.force").value(true))
                .andRespond(withSuccess());
        server.expect(requestTo(REPO + "pulls"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(
                        "{\"number\":9,\"html_url\":\"https://github.com/ZirekHQ/eDeng/pull/9\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(propose(Optional.empty(), DRAFT, () -> true))
                .isEqualTo(Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/9")));
        server.verify();
    }

    @Test
    void an_open_pull_request_with_the_right_file_gets_the_new_text_without_a_commit() {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "git/commits/old-proposal"))
                .andRespond(withSuccess(
                        "{\"sha\":\"old-proposal\",\"tree\":{\"sha\":\"t\"},\"parents\":[{\"sha\":\"main-sha\"}]}",
                        MediaType.APPLICATION_JSON));
        expectFile(DRAFT, BRANCH, "pack");
        server.expect(requestTo(REPO + "pulls/7"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(jsonPath("$.body").value("the body"))
                .andRespond(withSuccess());

        assertThat(propose(Optional.empty(), DRAFT, () -> true))
                .isEqualTo(Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/7")));
        server.verify();
    }

    @Test
    void an_open_pull_request_without_the_file_is_replaced() {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "git/commits/old-proposal"))
                .andRespond(withSuccess(
                        "{\"sha\":\"old-proposal\",\"tree\":{\"sha\":\"t\"},\"parents\":[{\"sha\":\"main-sha\"}]}",
                        MediaType.APPLICATION_JSON));
        expectNoFile(CRATE, BRANCH);
        expectProposal(CRATE, "pack");
        server.expect(requestTo(REPO + "pulls/7"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withSuccess());

        assertThat(propose(Optional.of("old"), CRATE, () -> true))
                .isEqualTo(Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/7")));
        server.verify();
    }

    @Test
    void the_word_file_is_read_beside_the_manifest_at_the_same_commit() {
        String words = "crates/edeng-zxx/pack/volunteers.tsv";
        expectFile(words, "main-sha", "written\tsay\tnote\n");
        PackTarget.Snapshot manifest = new PackTarget.Snapshot(Optional.of("schema = 1\n"), "main-sha", CRATE);

        assertThat(target.beside(manifest, "volunteers.tsv"))
                .isEqualTo(Result.ok(new PackTarget.Snapshot(Optional.of("written\tsay\tnote\n"), "main-sha", words)));
        server.verify();
    }

    @Test
    void a_missing_word_file_is_reported_empty() {
        expectNoFile("drafts/zxx/volunteers.tsv", "main-sha");
        PackTarget.Snapshot manifest = new PackTarget.Snapshot(Optional.of("schema = 1\n"), "main-sha", DRAFT);

        assertThat(target.beside(manifest, "volunteers.tsv"))
                .isEqualTo(
                        Result.ok(new PackTarget.Snapshot(Optional.empty(), "main-sha", "drafts/zxx/volunteers.tsv")));
        server.verify();
    }

    @Test
    void a_word_file_proposal_commits_that_file_alone() {
        String words = "crates/edeng-zxx/pack/volunteers.tsv";
        expectOpenPulls("[]");
        server.expect(requestTo(REPO + "git/commits/main-sha"))
                .andRespond(withSuccess(
                        "{\"sha\":\"main-sha\",\"tree\":{\"sha\":\"main-tree\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(REPO + "git/trees"))
                .andExpect(jsonPath("$.tree.length()").value(1))
                .andExpect(jsonPath("$.tree[0].path").value(words))
                .andRespond(withSuccess("{\"sha\":\"new-tree\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(REPO + "git/commits"))
                .andRespond(withSuccess("{\"sha\":\"proposal-sha\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(REPO + "git/refs")).andRespond(withStatus(HttpStatus.CREATED));
        server.expect(requestTo(REPO + "pulls"))
                .andRespond(withSuccess(
                        "{\"number\":8,\"html_url\":\"https://github.com/ZirekHQ/eDeng/pull/8\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(propose(Optional.of("written\tsay\tnote\n"), words, () -> true))
                .isEqualTo(Result.ok(URI.create("https://github.com/ZirekHQ/eDeng/pull/8")));
        server.verify();
    }

    @Test
    void withdrawing_closes_the_open_pull_request_and_leaves_the_branch() {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "pulls/7"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(jsonPath("$.state").value("closed"))
                .andRespond(withSuccess());

        assertThat(target.withdraw("zxx", () -> true)).isEqualTo(Result.ok(null));
        server.verify();
    }

    @Test
    void withdrawing_without_an_open_pull_request_changes_nothing() {
        expectOpenPulls("[]");

        assertThat(target.withdraw("zxx", () -> true)).isEqualTo(Result.ok(null));
        server.verify();
    }

    private Result<SourceError, URI> propose(Optional<String> current, String path, BooleanSupplier held) {
        return target.propose("zxx", new PackTarget.Snapshot(current, "main-sha", path), "pack", "the body", held);
    }

    private static final Result<SourceError, URI> LOST =
            Result.err(new SourceError.Transient("the publish lock was lost"));

    private void expectMainCommit() {
        server.expect(requestTo(REPO + "git/commits/main-sha"))
                .andRespond(withSuccess(
                        "{\"sha\":\"main-sha\",\"tree\":{\"sha\":\"main-tree\"}}", MediaType.APPLICATION_JSON));
    }

    /** Held for the first {@code writes} times it is asked. */
    private static BooleanSupplier heldFor(int writes) {
        AtomicInteger asked = new AtomicInteger();
        return () -> asked.incrementAndGet() <= writes;
    }

    @Test
    void without_the_lock_nothing_is_written() {
        expectOpenPulls("[]");
        expectMainCommit();

        assertThat(propose(Optional.empty(), DRAFT, () -> false)).isEqualTo(LOST);
        server.verify();
    }

    @Test
    void a_lock_lost_after_the_tree_creates_no_commit() {
        expectOpenPulls("[]");
        expectMainCommit();
        server.expect(requestTo(REPO + "git/trees"))
                .andRespond(withSuccess("{\"sha\":\"new-tree\"}", MediaType.APPLICATION_JSON));

        assertThat(propose(Optional.empty(), DRAFT, heldFor(1))).isEqualTo(LOST);
        server.verify();
    }

    @Test
    void a_lock_lost_while_the_branch_was_being_created_forces_nothing() {
        expectOpenPulls("[]");
        expectCommit(DRAFT, "pack");
        server.expect(requestTo(REPO + "git/refs")).andRespond(withStatus(HttpStatusCode.valueOf(422)));

        assertThat(propose(Optional.empty(), DRAFT, heldFor(3))).isEqualTo(LOST);
        server.verify();
    }

    @Test
    void a_lock_lost_after_the_branch_moved_opens_no_pull_request() {
        expectOpenPulls("[]");
        expectProposal(DRAFT, "pack");

        assertThat(propose(Optional.empty(), DRAFT, heldFor(3))).isEqualTo(LOST);
        server.verify();
    }

    @Test
    void without_the_lock_the_open_pull_request_is_not_updated() {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "git/commits/old-proposal"))
                .andRespond(withSuccess(
                        "{\"sha\":\"old-proposal\",\"tree\":{\"sha\":\"t\"},\"parents\":[{\"sha\":\"main-sha\"}]}",
                        MediaType.APPLICATION_JSON));
        expectFile(CRATE, BRANCH, "pack");

        assertThat(propose(Optional.of("old"), CRATE, () -> false)).isEqualTo(LOST);
        server.verify();
    }

    @Test
    void without_the_lock_the_open_pull_request_is_not_closed() {
        expectOpenPulls(PULL);

        assertThat(target.withdraw("zxx", () -> false))
                .isEqualTo(Result.err(new SourceError.Transient("the publish lock was lost")));
        server.verify();
    }

    @Test
    void a_pull_request_merged_while_it_was_updated_asks_for_another_run() {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "git/commits/old-proposal"))
                .andRespond(withSuccess(
                        "{\"sha\":\"old-proposal\",\"tree\":{\"sha\":\"t\"},\"parents\":[{\"sha\":\"main-sha\"}]}",
                        MediaType.APPLICATION_JSON));
        expectFile(CRATE, BRANCH, "pack");
        server.expect(requestTo(REPO + "pulls/7"))
                .andRespond(withSuccess("{\"state\":\"closed\"}", MediaType.APPLICATION_JSON));

        assertThat(propose(Optional.of("old"), CRATE, () -> true))
                .isEqualTo(Result.err(new SourceError.Transient("the pull request was closed during the run")));
        server.verify();
    }

    @Test
    void a_refused_update_of_a_pull_request_that_closed_asks_for_another_run() {
        expectRefusedUpdate("closed");

        assertThat(propose(Optional.of("old"), CRATE, () -> true))
                .isEqualTo(Result.err(new SourceError.Transient("the pull request was closed during the run")));
        server.verify();
    }

    @Test
    void a_refused_update_of_an_open_pull_request_stays_refused() {
        expectRefusedUpdate("open");

        assertThat(propose(Optional.of("old"), CRATE, () -> true))
                .isEqualTo(
                        Result.err(new SourceError.Rejected("GitHub rejected the request: 422 UNPROCESSABLE_CONTENT")));
        server.verify();
    }

    private void expectRefusedUpdate(String stateAfter) {
        expectOpenPulls(PULL);
        server.expect(requestTo(REPO + "git/commits/old-proposal"))
                .andRespond(withSuccess(
                        "{\"sha\":\"old-proposal\",\"tree\":{\"sha\":\"t\"},\"parents\":[{\"sha\":\"main-sha\"}]}",
                        MediaType.APPLICATION_JSON));
        expectFile(CRATE, BRANCH, "pack");
        server.expect(requestTo(REPO + "pulls/7")).andRespond(withStatus(HttpStatusCode.valueOf(422)));
        server.expect(requestTo(REPO + "pulls/7"))
                .andRespond(withSuccess("{\"state\":\"" + stateAfter + "\"}", MediaType.APPLICATION_JSON));
    }

    @Test
    void a_refusal_is_a_value_and_not_an_exception() {
        server.expect(requestTo(REPO + "git/ref/heads/main")).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThat(target.current("zxx"))
                .isEqualTo(Result.err(new SourceError.Rejected("GitHub rejected the request: 401 UNAUTHORIZED")));
    }
}
