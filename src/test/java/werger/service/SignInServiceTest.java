package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.UserRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class SignInServiceTest {
    private static final String SUBJECT = "user-1";
    private static final Instant DELETED = Instant.parse("2026-11-11T12:00:00.300Z");
    private static final User USER = new User(
            UUID.randomUUID(),
            SUBJECT,
            Role.CONTRIBUTOR,
            UserStatus.ACTIVE,
            ZoneId.of("UTC"),
            Optional.empty(),
            Optional.empty(),
            false);
    private static final Result<SignInError, User> REFUSED = Result.err(new SignInError.SignedInBeforeDeletion());

    /** Hand-rolled stub: the SQL itself, the rollback and the races are proven in the integration tests. */
    private static class StubUsers extends UserRepo {
        private final Optional<Instant> deletion;
        private final List<User> stored;

        StubUsers(Optional<Instant> deletion, List<User> stored) {
            super(new JdbcTemplate());
            this.deletion = deletion;
            this.stored = new ArrayList<>(stored);
        }

        @Override
        public Optional<User> findByAuthProviderRef(String subject) {
            return stored.stream().findFirst();
        }

        @Override
        public void provision(String subject) {
            stored.add(USER);
        }

        @Override
        public Optional<Instant> findDeletion(String subject) {
            return deletion;
        }
    }

    private static Result<SignInError, User> signIn(
            Optional<Instant> deletion, List<User> stored, Optional<Instant> signedInAt) {
        return new SignInService(new StubUsers(deletion, stored), NoTransactions.template())
                .signIn(SUBJECT, signedInAt);
    }

    private static Result<SignInError, User> afterDeletion(String signedInAt) {
        return signIn(Optional.of(DELETED), List.of(), Optional.of(Instant.parse(signedInAt)));
    }

    @Test
    void aSubjectThatNeverDeletedAnAccountIsAdmitted() {
        assertThat(signIn(Optional.empty(), List.of(), Optional.empty())).isEqualTo(Result.ok(USER));
        assertThat(signIn(Optional.empty(), List.of(USER), Optional.empty())).isEqualTo(Result.ok(USER));
    }

    @Test
    void aSignInFromBeforeTheDeletionIsRefused() {
        assertThat(afterDeletion("2026-11-11T11:00:00Z")).isEqualTo(REFUSED);
    }

    @Test
    void aSignInWithinTheClockToleranceIsRefused() {
        assertThat(afterDeletion("2026-11-11T12:00:01Z")).isEqualTo(REFUSED);
        assertThat(afterDeletion("2026-11-11T12:00:01.300Z")).isEqualTo(REFUSED);
        assertThat(afterDeletion("2026-11-11T12:00:01.301Z")).isEqualTo(Result.ok(USER));
    }

    @Test
    void anAccountThatIsMissingWithoutADeletionIsADefect() {
        StubUsers users = new StubUsers(Optional.empty(), List.of()) {
            @Override
            public Optional<User> findByAuthProviderRef(String subject) {
                return Optional.empty();
            }
        };
        SignInService service = new SignInService(users, NoTransactions.template());

        assertThatThrownBy(() -> service.signIn(SUBJECT, Optional.of(DELETED)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aSignInAfterTheClockToleranceIsAdmitted() {
        assertThat(afterDeletion("2026-11-11T12:00:02Z")).isEqualTo(Result.ok(USER));
    }

    @Test
    void aSignInWithoutATimeIsRefusedAfterADeletion() {
        assertThat(signIn(Optional.of(DELETED), List.of(), Optional.empty())).isEqualTo(REFUSED);
    }

    @Test
    void aSignInFromBeforeTheDeletionDoesNotReachTheNewAccount() {
        assertThat(signIn(Optional.of(DELETED), List.of(USER), Optional.of(DELETED.minusSeconds(60))))
                .isEqualTo(REFUSED);
    }
}
