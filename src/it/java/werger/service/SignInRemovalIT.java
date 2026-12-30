package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.SignInRemovalRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.User;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/** The waiting sign-in records in the database. The provider is a stand-in. */
class SignInRemovalIT {
    private static final SignInRecords REMOVES = _ -> Result.ok(null);
    private static final SignInRecords FAILS = _ -> Result.err(new SignInRecordError.Unavailable("down"));

    private ItFixture db;
    private UserRepo users;
    private SignInRemovalRepo pending;
    private SignInService signIns;
    private String subject;
    private User user;

    @BeforeEach
    void signUp() {
        db = ItFixture.open("sign-in-removal-it");
        users = new UserRepo(db.jdbc());
        pending = new SignInRemovalRepo(db.jdbc());
        signIns = new SignInService(users, db.transactions());
        subject = db.newSubject();
        user = signIns.signIn(subject).fold(error -> null, found -> found);
        db.remember(user.id());
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private SignInRemoval removal(SignInRecords records) {
        return new SignInRemoval(records, pending, (_, _) -> {});
    }

    private Result<DeletionError, SignInRecordState> delete(SignInRecords records) {
        return new AccountDeletionService(
                        users,
                        new WorkItemRepo(db.jdbc()),
                        db.transactions(),
                        new PackEntryRepo(db.jdbc()),
                        _ -> {},
                        removal(records)::remove)
                .delete(user);
    }

    @Test
    void theWaitingRecordIsWrittenAndRolledBackWithThePurge() {
        db.transactions().executeWithoutResult(status -> {
            users.purge(user.id());
            assertThat(pending.subjects()).contains(subject);
            status.setRollbackOnly();
        });

        assertThat(pending.subjects()).doesNotContain(subject);
    }

    @Test
    void aRemovedRecordNoLongerWaits() {
        assertThat(delete(REMOVES)).isEqualTo(Result.ok(SignInRecordState.REMOVED));

        assertThat(pending.subjects()).doesNotContain(subject);
    }

    @Test
    void aRecordThatCannotBeRemovedKeepsWaiting() {
        assertThat(delete(FAILS)).isEqualTo(Result.ok(SignInRecordState.PENDING));

        assertThat(pending.subjects()).containsOnlyOnce(subject);
    }

    @Test
    void aRestartedServerRemovesTheWaitingRecord() throws InterruptedException {
        delete(FAILS);
        Map<String, Boolean> waitingWhenAsked = new ConcurrentHashMap<>();
        SignInRecords records = asked -> {
            waitingWhenAsked.put(asked, pending.subjects().contains(asked));
            return Result.ok(null);
        };

        removal(records).catchUp().join();

        assertThat(waitingWhenAsked).containsEntry(subject, true);
        assertThat(pending.subjects()).doesNotContain(subject);
    }

    @Test
    void theSubjectIsRefusedWhileItsRecordWaitsAndAfterwards() throws InterruptedException {
        Result<SignInError, User> refused = Result.err(new SignInError.DeletedSubject());
        delete(FAILS);

        assertThat(signIns.signIn(subject)).isEqualTo(refused);
        removal(REMOVES).catchUp().join();

        assertThat(signIns.signIn(subject)).isEqualTo(refused);
    }
}
