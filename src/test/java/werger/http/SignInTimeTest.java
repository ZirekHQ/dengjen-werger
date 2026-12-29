package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class SignInTimeTest {
    private static final Instant SIGNED_IN = Instant.parse("2026-11-11T12:00:00Z");
    private static final Instant REFRESHED = SIGNED_IN.plusSeconds(3600);

    private static Jwt.Builder token() {
        return Jwt.withTokenValue("t").header("alg", "ES256").subject("user-1");
    }

    private static Map<String, Object> method(String name, Instant at) {
        return Map.of("method", name, "timestamp", at.getEpochSecond());
    }

    @Test
    void aRefreshedTokenKeepsTheTimeOfItsSignIn() {
        Jwt token = token().issuedAt(REFRESHED)
                .claim("amr", List.of(method("otp", SIGNED_IN)))
                .build();

        assertThat(SignInTime.of(token)).contains(SIGNED_IN);
    }

    @Test
    void aSecondFactorAddedLaterIsNotANewSignIn() {
        Jwt token = token().issuedAt(REFRESHED)
                .claim("amr", List.of(method("totp", REFRESHED), method("oauth", SIGNED_IN)))
                .build();

        assertThat(SignInTime.of(token)).contains(SIGNED_IN);
    }

    @Test
    void withoutAMethodTimeTheIssueTimeCounts() {
        assertThat(SignInTime.of(token().issuedAt(REFRESHED).build())).contains(REFRESHED);
        assertThat(SignInTime.of(
                        token().issuedAt(REFRESHED).claim("amr", List.of()).build()))
                .contains(REFRESHED);
        assertThat(SignInTime.of(token().issuedAt(REFRESHED)
                        .claim("amr", List.of("otp", Map.of("method", "otp")))
                        .build()))
                .contains(REFRESHED);
    }

    @Test
    void aTokenWithoutAnIssueTimeHasNoSignInTime() {
        assertThat(SignInTime.of(
                        token().claim("amr", List.of(method("otp", SIGNED_IN))).build()))
                .isEmpty();
    }
}
