package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.UserRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.SignInService;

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

    private static Optional<Instant> signInTimeWith(Object amr) {
        return SignInTime.of(token().issuedAt(REFRESHED).claim("amr", amr).build());
    }

    @Test
    void withoutAmrOrWithAnEmptyListTheIssueTimeCounts() {
        assertThat(SignInTime.of(token().issuedAt(REFRESHED).build())).contains(REFRESHED);
        assertThat(signInTimeWith(List.of())).contains(REFRESHED);
    }

    @Test
    void anAmrWithAnUnreadableMethodHasNoSignInTime() {
        assertThat(signInTimeWith(List.of("otp", "totp"))).isEmpty();
        assertThat(signInTimeWith(List.of(Map.of("method", "otp")))).isEmpty();
        assertThat(signInTimeWith(List.of(method("totp", REFRESHED), Map.of("method", "otp"))))
                .isEmpty();
    }

    @Test
    void anAmrThatIsNotAListHasNoSignInTime() {
        assertThat(signInTimeWith("otp")).isEmpty();
        assertThat(signInTimeWith(method("otp", SIGNED_IN))).isEmpty();
        assertThat(signInTimeWith(null)).isEmpty();
    }

    @Test
    void anUnreadableAmrDoesNotRefuseAPersonWhoNeverDeletedAnAccount() {
        User user = new User(
                UUID.randomUUID(),
                "user-1",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        UserRepo users = mock(UserRepo.class);
        when(users.findByAuthProviderRef("user-1")).thenReturn(Optional.of(user));
        SignInService signIns = new SignInService(users, mock(TransactionTemplate.class));

        assertThat(signIns.signIn("user-1", signInTimeWith(List.of("otp")))).isEqualTo(Result.ok(user));
    }

    @Test
    void aTokenWithoutAnIssueTimeHasNoSignInTime() {
        assertThat(SignInTime.of(
                        token().claim("amr", List.of(method("otp", SIGNED_IN))).build()))
                .isEmpty();
    }
}
