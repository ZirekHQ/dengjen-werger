package werger.http;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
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
     * @return the earliest time in {@code amr}, or {@code iat} when {@code amr} is absent or an empty list; empty
     *     without {@code iat}, or when {@code amr} is not a list or holds a method without a readable time
     */
    static Optional<Instant> of(Jwt token) {
        Object methods = token.getClaims().getOrDefault(AUTHENTICATION_METHODS, List.of());
        return Optional.ofNullable(token.getIssuedAt()).flatMap(issuedAt -> signInTime(methods, issuedAt));
    }

    private static Optional<Instant> signInTime(Object methods, Instant issuedAt) {
        if (!(methods instanceof List<?> list)) {
            return Optional.empty();
        }
        return list.isEmpty() ? Optional.of(issuedAt) : earliest(list);
    }

    private static Optional<Instant> earliest(List<?> methods) {
        List<Instant> times = methods.stream().flatMap(SignInTime::time).toList();
        return times.size() == methods.size() ? times.stream().min(Comparator.naturalOrder()) : Optional.empty();
    }

    private static Stream<Instant> time(Object method) {
        return method instanceof Map<?, ?> entry && entry.get("timestamp") instanceof Number seconds
                ? Stream.of(Instant.ofEpochSecond(seconds.longValue()))
                : Stream.empty();
    }
}
