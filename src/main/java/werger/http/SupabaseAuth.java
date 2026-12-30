package werger.http;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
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

    // The page's script accepts the same addresses.
    private static final Pattern PROJECT_URL = Pattern.compile("https://[a-z0-9-]+\\.supabase\\.co");

    private static final MappedJwtClaimSetConverter DEFAULT_CLAIM_TYPES =
            MappedJwtClaimSetConverter.withDefaults(Map.of());

    /** Paths served without a token. */
    private static final String[] PUBLIC_PATHS = {"/healthz", "/", "/index.html", "/app.js", "/app.css", "/page-config"
    };

    /**
     * Every route needs a valid token except the health check, which the platform probes without one, and the page
     * itself with its sign-in settings, which a visitor loads before signing in.
     *
     * @param http the security builder Spring passes in
     * @return the filter chain
     * @throws Exception if the builder rejects the configuration
     */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(requests -> requests.requestMatchers(PUBLIC_PATHS)
                        .permitAll()
                        .anyRequest()
                        .authenticated())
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
        decoder.setClaimSetConverter(SupabaseAuth::typedClaims);
        return decoder;
    }

    /**
     * Spring's default claim types, without the {@code iat} Spring derives from {@code exp} when a token has none: that
     * made-up time lies in the future and would pass for a recent sign-in.
     *
     * @param claims the claims as the token carries them
     * @return the claims as {@link Jwt} expects them
     */
    private static Map<String, Object> typedClaims(Map<String, Object> claims) {
        Map<String, Object> typed = new HashMap<>(DEFAULT_CLAIM_TYPES.convert(claims));
        if (claims.get(JwtClaimNames.IAT) == null) {
            typed.remove(JwtClaimNames.IAT);
        }
        return typed;
    }

    /**
     * The issuer Supabase Auth writes into its tokens for this project.
     *
     * @param projectUrl the Supabase project URL, with or without a trailing slash
     * @return the project's Auth issuer
     * @throws IllegalArgumentException if the URL is not {@code https://<project>.supabase.co}
     */
    static String issuer(String projectUrl) {
        String trimmed = projectUrl(projectUrl);
        if (!PROJECT_URL.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "werger.auth.supabase-url must look like https://abcd.supabase.co, got: " + projectUrl);
        }
        return trimmed + "/auth/v1";
    }

    /**
     * The project URL without surrounding spaces or trailing slashes, so paths can be appended to it.
     *
     * @param projectUrl the configured Supabase project URL
     * @return the URL as the issuer and the page expect it
     */
    static String projectUrl(String projectUrl) {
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
