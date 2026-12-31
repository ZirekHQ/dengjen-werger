package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class SupabaseAuthTest {
    private static final String ISSUER = "https://test-project.supabase.co/auth/v1";
    private static final String POLICY = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; "
            + "style-src 'self'; img-src 'self'; media-src blob:; "
            + "connect-src 'self' https://test-project.supabase.co; base-uri 'none'; form-action 'none'; "
            + "frame-ancestors 'none'";

    @Autowired
    private MockMvc mvc;

    private HttpServer jwks;

    /** Stops the local key server if a test started one. */
    @AfterEach
    void stopKeyServer() {
        if (jwks != null) {
            jwks.stop(0);
        }
    }

    @Test
    void aRequestWithoutATokenIsUnauthorized() throws Exception {
        mvc.perform(get("/anything")).andExpect(status().isUnauthorized());
    }

    @Test
    void aRequestWithAValidTokenGetsPastSignIn() throws Exception {
        mvc.perform(get("/anything").with(jwt())).andExpect(status().isNotFound());
    }

    @Test
    void theHealthCheckNeedsNoToken() throws Exception {
        mvc.perform(get("/healthz")).andExpect(status().isOk());
    }

    @Test
    void thePagesFilesNeedNoToken() throws Exception {
        mvc.perform(get("/app.js")).andExpect(status().isOk());
        mvc.perform(get("/app.css")).andExpect(status().isOk());
    }

    @Test
    void thePagesIconIsNamedByThePageAndNeedsNoToken() throws Exception {
        mvc.perform(get("/")).andExpect(content().string(containsString("<link rel=\"icon\" href=\"icon.svg\"")));
        mvc.perform(get("/icon.svg"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/svg+xml"));
    }

    // Listed from the directory, so that a new script or style sheet cannot be left out of the public paths.
    @ParameterizedTest
    @MethodSource("pageFiles")
    void theVolunteerPagesFilesNeedNoToken(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isOk());
    }

    @Test
    void theVendorSourceNoteNeedsNoToken() throws Exception {
        mvc.perform(get("/vendor/SOURCE.txt")).andExpect(status().isOk());
    }

    static List<String> pageFiles() throws IOException {
        Path root = Path.of("src/main/resources/static");
        try (Stream<Path> top = Files.list(root);
                Stream<Path> vendor = Files.list(root.resolve("vendor"))) {
            return Stream.concat(top, vendor)
                    .filter(file ->
                            file.toString().endsWith(".js") || file.toString().endsWith(".css"))
                    .map(file -> "/" + root.relativize(file).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    @Test
    void theWasmModuleIsServedAsOne() throws Exception {
        mvc.perform(get("/vendor/edeng_wasm_bg.wasm"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/wasm"));
    }

    @Test
    void anUnlistedFileBelowVendorNeedsAToken() throws Exception {
        mvc.perform(get("/vendor/other.js")).andExpect(status().isUnauthorized());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/index.html"})
    void thePageCarriesItsSignInSettingsAndPolicyWithoutAToken(String path) throws Exception {
        mvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(content().contentType("text/html;charset=UTF-8"))
                .andExpect(content()
                        .string(containsString(
                                "<meta name=\"supabase-url\" content=\"https://test-project.supabase.co\">")))
                .andExpect(content()
                        .string(containsString(
                                "<meta name=\"supabase-publishable-key\" content=\"test-publishable-key\">")))
                .andExpect(content().string(containsString("/ˈwelat/")))
                .andExpect(header().string("Content-Security-Policy", POLICY))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
    }

    @Test
    void anApiAnswerCarriesThePolicyToo() throws Exception {
        mvc.perform(get("/anything"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Security-Policy", POLICY));
    }

    @Test
    void theOldSettingsRouteIsNeitherPublicNorServed() throws Exception {
        mvc.perform(get("/page-config")).andExpect(status().isUnauthorized());
        mvc.perform(get("/page-config").with(jwt())).andExpect(status().isNotFound());
    }

    @Test
    void theIssuerIsTheProjectsAuthPath() {
        assertThat(SupabaseAuth.issuer(" https://abcd.supabase.co/ ")).isEqualTo("https://abcd.supabase.co/auth/v1");
    }

    @Test
    void everyTrailingSlashIsDropped() {
        assertThat(SupabaseAuth.projectUrl("https://abcd.supabase.co///")).isEqualTo("https://abcd.supabase.co");
        assertThat(SupabaseAuth.projectUrl("///")).isEmpty();
    }

    @Test
    void aProjectUrlThatIsNotHttpsIsRefused() {
        assertThatThrownBy(() -> SupabaseAuth.issuer("http://abcd.supabase.co"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SupabaseAuth.issuer("")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://example.org",
                "https://supabase.co",
                "https://abcd.supabase.co.example.org",
                "https://example.org/abcd.supabase.co",
                "https://abcd.supabase.co@example.org",
                "https://abcd.supabase.co/path",
                "https://abcd.supabase.co:8443",
                "https://a.b.supabase.co",
                "https://ABCD.supabase.co",
                "https://abcd.supabase.co\n.example.org",
                "https://abcd.supabase.co; script-src *"
            })
    void anAddressThatIsNotASupabaseProjectIsRefused(String address) {
        assertThatThrownBy(() -> SupabaseAuth.issuer(address)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSignedInUsersTokenIsValid() {
        assertThat(SupabaseAuth.validator(ISSUER)
                        .validate(token(ISSUER, List.of("authenticated")))
                        .hasErrors())
                .isFalse();
    }

    @Test
    void aTokenFromAnotherProjectIsInvalid() {
        assertThat(SupabaseAuth.validator(ISSUER)
                        .validate(token("https://other.supabase.co/auth/v1", List.of("authenticated")))
                        .hasErrors())
                .isTrue();
    }

    @Test
    void aTokenNotIssuedToASignedInUserIsInvalid() {
        assertThat(SupabaseAuth.validator(ISSUER)
                        .validate(token(ISSUER, List.of("anon")))
                        .hasErrors())
                .isTrue();
        assertThat(SupabaseAuth.validator(ISSUER).validate(token(ISSUER, null)).hasErrors())
                .isTrue();
    }

    @Test
    void theDecoderAcceptsATokenSignedWithThePublishedEs256Key() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("k1").generate();
        String issuer = serveKeys(new JWKSet(key.toPublicJWK()));

        Jwt decoded = SupabaseAuth.decoder(issuer).decode(sign(key, issuer, "authenticated"));

        assertThat(decoded.getSubject()).isEqualTo("user-1");
    }

    @Test
    void theDecoderRefusesATokenSignedWithAnUnpublishedKey() throws Exception {
        ECKey published = new ECKeyGenerator(Curve.P_256).keyID("k1").generate();
        ECKey other = new ECKeyGenerator(Curve.P_256).keyID("k1").generate();
        String issuer = serveKeys(new JWKSet(published.toPublicJWK()));
        JwtDecoder decoder = SupabaseAuth.decoder(issuer);
        String forged = sign(other, issuer, "authenticated");

        assertThatThrownBy(() -> decoder.decode(forged)).isInstanceOf(BadJwtException.class);
    }

    @Test
    void theDecoderRefusesAnAnonymousToken() throws Exception {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("k1").generate();
        String issuer = serveKeys(new JWKSet(key.toPublicJWK()));
        JwtDecoder decoder = SupabaseAuth.decoder(issuer);
        String anonymous = sign(key, issuer, "anon");

        assertThatThrownBy(() -> decoder.decode(anonymous)).isInstanceOf(JwtValidationException.class);
    }

    @Test
    void theConfiguredDecoderIsBuiltFromTheProjectUrl() {
        assertThat(new SupabaseAuth().jwtDecoder("https://abcd.supabase.co")).isNotNull();
    }

    /**
     * Serves {@code keys} at a local issuer's JWKS path, so the decoder fetches real keys without reaching Supabase.
     *
     * @param keys the key set to publish
     * @return the local issuer
     * @throws IOException if the server cannot start
     */
    private String serveKeys(JWKSet keys) throws IOException {
        byte[] body = keys.toString().getBytes(StandardCharsets.UTF_8);
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/auth/v1/.well-known/jwks.json", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        jwks.start();
        return "http://127.0.0.1:" + jwks.getAddress().getPort() + "/auth/v1";
    }

    /**
     * A token for user-1 signed with {@code key}, as Supabase would issue it.
     *
     * @param key the signing key
     * @param issuer the iss claim
     * @param audience the aud claim
     * @return the serialized token
     * @throws JOSEException if signing fails
     */
    private static String sign(ECKey key, String issuer, String audience) throws JOSEException {
        return sign(key, claims(issuer, audience).build());
    }

    private static JWTClaimsSet.Builder claims(String issuer, String audience) {
        return new JWTClaimsSet.Builder()
                .subject("user-1")
                .issuer(issuer)
                .audience(audience)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)));
    }

    private static String sign(ECKey key, JWTClaimsSet claims) throws JOSEException {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }

    /**
     * A decoded token with the given issuer and audience, valid for the next five minutes.
     *
     * @param issuer the iss claim
     * @param audience the aud claim, or null to leave it out
     * @return the token
     */
    private static Jwt token(String issuer, List<String> audience) {
        Jwt.Builder builder = Jwt.withTokenValue("t")
                .header("alg", "ES256")
                .subject("user-1")
                .issuer(issuer)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        if (audience != null) {
            builder.audience(audience);
        }
        return builder.build();
    }
}
