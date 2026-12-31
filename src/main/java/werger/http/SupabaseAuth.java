package werger.http;

import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Accepts only requests carrying a sign-in token that Supabase Auth issued for this project. Supabase signs with the
 * project's asymmetric keys and publishes them at its JWKS endpoint, so the backend never holds a signing secret.
 */
@Configuration
public class SupabaseAuth {
    /** The audience Supabase puts on a signed-in user's token; anonymous and service tokens carry other roles. */
    static final String AUDIENCE = "authenticated";

    // Strict, because the value goes into the policy header and must not hold ";" or whitespace.
    private static final Pattern PROJECT_URL = Pattern.compile("https://[a-z0-9-]+\\.supabase\\.co");

    private static final Pattern HOST_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private static final int MAX_HOST_NAME_LENGTH = 253;

    /** Paths served without a token. */
    static final String[] PUBLIC_PATHS = {
        "/healthz",
        "/",
        "/index.html",
        "/app.js",
        "/app.css",
        "/icon.svg",
        "/volunteer.js",
        "/volunteer-invite.js",
        "/volunteer-voice.js",
        "/volunteer-audio.js",
        "/volunteer-check.js",
        "/volunteer-draft.js",
        "/volunteer-entries.js",
        "/volunteer-forms.js",
        "/volunteer-life.js",
        "/volunteer-try.js",
        "/volunteer-offer.js",
        "/volunteer-pick.js",
        "/volunteer-review.js",
        "/volunteer-tables.js",
        "/volunteer-text.js",
        "/vendor/edeng_wasm.js",
        "/vendor/edeng_wasm_bg.wasm",
        "/vendor/SOURCE.txt"
    };

    /**
     * Every route needs a valid token except the health check, which the platform probes without one, and the page with
     * its scripts, styles and eDeng module, which a visitor loads before signing in. Every answer to a request that Spring's firewall accepts carries
     * a Content Security Policy that lets the page reach this server and the project's Supabase only.
     *
     * @param http the security builder Spring passes in
     * @param projectUrl the Supabase project URL
     * @param customDomain the project's custom domain, or blank
     * @return the filter chain
     * @throws Exception if the builder rejects the configuration
     */
    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            @Value("${werger.auth.supabase-url}") String projectUrl,
            @Value("${werger.auth.supabase-custom-domain}") String customDomain)
            throws Exception {
        String policy = contentSecurityPolicy(pageUrl(projectUrl, customDomain));
        return http.authorizeHttpRequests(requests -> requests.requestMatchers(PUBLIC_PATHS)
                        .permitAll()
                        .anyRequest()
                        .authenticated())
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(policy)))
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }

    /**
     * Verifies tokens against the project's published keys, issuer and audience.
     *
     * @param projectUrl the Supabase project URL, such as {@code https://abcd.supabase.co}
     * @return the decoder Spring Security uses for bearer tokens
     */
    @Bean
    JwtDecoder jwtDecoder(@Value("${werger.auth.supabase-url}") String projectUrl) {
        return decoder(issuer(projectUrl));
    }

    /**
     * A decoder that fetches keys from the issuer's JWKS endpoint, as Supabase Auth publishes them.
     *
     * @param issuer the project's Auth issuer
     * @return the decoder
     */
    static JwtDecoder decoder(String issuer) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(issuer + "/.well-known/jwks.json")
                .jwsAlgorithms(algorithms -> {
                    algorithms.add(SignatureAlgorithm.ES256);
                    algorithms.add(SignatureAlgorithm.RS256);
                })
                .build();
        decoder.setJwtValidator(validator(issuer));
        return decoder;
    }

    /**
     * The issuer Supabase Auth writes into its tokens for this project.
     *
     * @param projectUrl the Supabase project URL, with or without a trailing slash
     * @return the project's Auth issuer
     * @throws IllegalArgumentException if the URL is not {@code https://<project>.supabase.co}
     */
    static String issuer(String projectUrl) {
        return checkedProjectUrl(projectUrl) + "/auth/v1";
    }

    /**
     * The project URL, refused unless it names a Supabase project.
     *
     * @param projectUrl the configured Supabase project URL
     * @return the URL without surrounding spaces or trailing slashes
     * @throws IllegalArgumentException if the URL is not {@code https://<project>.supabase.co}
     */
    static String checkedProjectUrl(String projectUrl) {
        String trimmed = projectUrl(projectUrl);
        if (!PROJECT_URL.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "werger.auth.supabase-url must look like https://abcd.supabase.co, got: " + projectUrl);
        }
        return trimmed;
    }

    /**
     * The address the page sends its Supabase requests to: the custom domain if one is set, else the project URL.
     *
     * @param projectUrl the configured Supabase project URL, checked in both cases
     * @param customDomain the project's custom domain as a bare host name, or blank for none
     * @return the {@code https} address
     * @throws IllegalArgumentException if either value is refused
     */
    static String pageUrl(String projectUrl, String customDomain) {
        String project = checkedProjectUrl(projectUrl);
        return customDomain.isBlank() ? project : "https://" + checkedCustomDomain(customDomain);
    }

    private static String checkedCustomDomain(String host) {
        if (!isCustomDomain(host)) {
            throw new IllegalArgumentException(
                    "werger.auth.supabase-custom-domain (SUPABASE_CUSTOM_DOMAIN) must be a lowercase host name such as"
                            + " auth.example.org, outside supabase.co and localhost, or blank");
        }
        return host;
    }

    private static boolean isCustomDomain(String host) {
        return host.length() <= MAX_HOST_NAME_LENGTH
                && isDottedName(List.of(host.split("\\.", -1)))
                && !isAtOrBelow(host, "supabase.co")
                && !isAtOrBelow(host, "localhost");
    }

    // No digit may start the last label, so no spelling of an IPv4 address passes.
    private static boolean isDottedName(List<String> labels) {
        return labels.size() > 1
                && labels.stream().allMatch(label -> HOST_LABEL.matcher(label).matches())
                && !Character.isDigit(labels.getLast().charAt(0));
    }

    private static boolean isAtOrBelow(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    private static String contentSecurityPolicy(String supabaseUrl) {
        // 'wasm-unsafe-eval' lets the page compile eDeng's module; it allows no eval of script.
        return "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; img-src 'self'; "
                + "media-src blob:; "
                + "connect-src 'self' " + supabaseUrl + "; base-uri 'none'; form-action 'none'; "
                + "frame-ancestors 'none'";
    }

    /**
     * The project URL without surrounding spaces or trailing slashes, so paths can be appended to it.
     *
     * @param projectUrl the configured Supabase project URL
     * @return the URL as the issuer and the page expect it
     */
    public static String projectUrl(String projectUrl) {
        String trimmed = projectUrl.strip();
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    /**
     * Checks expiry, the issuer, and that the token was issued to a signed-in user.
     *
     * @param issuer the project's Auth issuer
     * @return the combined validator
     */
    static OAuth2TokenValidator<Jwt> validator(String issuer) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new JwtClaimValidator<List<String>>(
                        JwtClaimNames.AUD, audience -> audience != null && audience.contains(AUDIENCE)));
    }
}
