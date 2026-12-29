package werger.http;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * When the person behind a Supabase token signed in. A refresh gives a token a new {@code iat} but keeps the times in
 * {@code amr}, one per authentication method the session has used, so the earliest of those is the sign-in.
 */
final class SignInTime {
    private static final String AUTHENTICATION_METHODS = "amr";

    private SignInTime() {}

    /**
     * The sign-in time of {@code token}.
     *
     * @param token a verified token
     * @return the earliest time in {@code amr}, or {@code iat} when {@code amr} has none; empty without {@code iat}
     */
    static Optional<Instant> of(Jwt token) {
        return Optional.ofNullable(token.getIssuedAt())
                .map(issuedAt -> firstMethodTime(token).orElse(issuedAt));
    }

    private static Optional<Instant> firstMethodTime(Jwt token) {
        return token.getClaims().get(AUTHENTICATION_METHODS) instanceof Collection<?> methods
                ? methods.stream().flatMap(SignInTime::time).min(Comparator.naturalOrder())
                : Optional.empty();
    }

    private static Stream<Instant> time(Object method) {
        return method instanceof Map<?, ?> entry && entry.get("timestamp") instanceof Number seconds
                ? Stream.of(Instant.ofEpochSecond(seconds.longValue()))
                : Stream.empty();
    }
}
