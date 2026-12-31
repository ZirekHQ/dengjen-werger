package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;

/** Needs the real server, because Tomcat does the compression. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StaticDeliveryTest {
    private static final String WASM = "/vendor/edeng_wasm_bg.wasm";
    private static final String NEVER_STORED = "no-cache, no-store, max-age=0, must-revalidate";
    private static final List<String> SECURITY_HEADERS =
            List.of("Content-Security-Policy", "X-Content-Type-Options", "X-Frame-Options", "Referrer-Policy");

    private final HttpClient client = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @ParameterizedTest
    @ValueSource(strings = {WASM, "/vendor/edeng_wasm.js", "/vendor/SOURCE.txt"})
    void aVendorFileIsKeptAndRevalidated(String path) throws Exception {
        var file = fetch(path);

        assertThat(file.statusCode()).isEqualTo(200);
        assertThat(file.headers().allValues("Cache-Control")).containsExactly("no-cache");
        assertThat(file.headers().firstValue("ETag"))
                .hasValueSatisfying(tag -> assertThat(tag).startsWith("W/\""));
        // Every jar entry has one fixed date, so a date would call a changed file unchanged.
        assertThat(file.headers().firstValue("Last-Modified")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/volunteer.js", "/healthz"})
    void everyOtherAnswerIsNeverStored(String path) throws Exception {
        assertThat(fetch(path).headers().allValues("Cache-Control")).containsExactly(NEVER_STORED);
    }

    @Test
    void aVendorFileHasTheSecurityHeadersOfThePage() throws Exception {
        var file = fetch(WASM);
        var page = fetch("/");

        for (var name : SECURITY_HEADERS) {
            assertThat(file.headers().allValues(name))
                    .as(name)
                    .isEqualTo(page.headers().allValues(name));
        }
        assertThat(file.headers().firstValue("Content-Security-Policy")).isPresent();
        assertThat(file.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "gzip"})
    void aRepeatedRequestWithTheValidatorGetsNoBody(String encoding) throws Exception {
        var tag = fetch(WASM, "Accept-Encoding", encoding)
                .headers()
                .firstValue("ETag")
                .orElseThrow();

        var again = fetch(WASM, "Accept-Encoding", encoding, "If-None-Match", tag);

        assertThat(again.statusCode()).isEqualTo(304);
        assertThat(again.body()).isEmpty();
    }

    @Test
    void theWasmIsCompressedForABrowserThatAcceptsGzip() throws Exception {
        var file = fetch(WASM, "Accept-Encoding", "gzip");

        assertThat(file.headers().firstValue("Content-Encoding")).contains("gzip");
        assertThat(new GZIPInputStream(new ByteArrayInputStream(file.body())).readAllBytes())
                .isEqualTo(new ClassPathResource("static" + WASM).getContentAsByteArray());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/volunteer.js", "/vendor/edeng_wasm.js", "/healthz"})
    void nothingButWasmIsCompressed(String path) throws Exception {
        assertThat(fetch(path, "Accept-Encoding", "gzip").headers().firstValue("Content-Encoding"))
                .isEmpty();
    }

    private HttpResponse<byte[]> fetch(String path, String... headers) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
