package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.AccountGuard;
import werger.service.EntryError;
import werger.service.PackEntryService;

class UserRepoIT {
    private static final String ADAPTER = "user-repo-it";

    private ItFixture db;
    private UserRepo repo;

    /** Opens the database, or skips the test when no credentials are set. */
    @BeforeEach
    void connect() {
        db = ItFixture.open(ADAPTER);
        repo = new UserRepo(db.jdbc());
    }

    /** Removes the users this test created. */
    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void anUnknownSubjectIsNotFound() {
        assertThat(repo.findByAuthProviderRef(db.newSubject())).isEmpty();
    }

    @Test
    void aStoredCommitmentIsRead() {
        String subject = db.newSubject();
        repo.provision(subject);
        db.jdbc()
                .update(
                        "update users set commitment_tier = 'medium', commitment_started_at = now(), "
                                + "timezone = 'Europe/Istanbul' where auth_provider_ref = ?",
                        subject);

        User user = repo.findByAuthProviderRef(subject).orElseThrow();

        assertThat(user.commitment())
                .hasValueSatisfying(c -> assertThat(c.tier().name()).isEqualTo("MEDIUM"));
        assertThat(user.timezone().getId()).isEqualTo("Europe/Istanbul");
    }

    private UUID userWithDetails() {
        UUID user = db.newUser();
        db.jdbc().update("update users set email = 'a@example.com', email_opt_in = true where id = ?", user);
        return user;
    }

    private String column(UUID user, String expression) {
        return db.jdbc()
                .queryForObject(
                        "select coalesce((" + expression + ")::text, 'none') from users where id = ?",
                        String.class,
                        user);
    }

    @Test
    void purgeRemovesTheEmailTheAuthLinkAndTheOptIn() {
        UUID user = userWithDetails();

        assertThat(repo.purge(user)).isTrue();

        assertThat(column(user, "email")).isEqualTo("none");
        assertThat(column(user, "auth_provider_ref")).isEqualTo("none");
        assertThat(column(user, "email_opt_in")).isEqualTo("false");
    }

    @Test
    void purgeMarksTheUserDeletedButKeepsTheRowSoTheirContributionsStayAttributed() {
        UUID user = userWithDetails();

        repo.purge(user);

        assertThat(column(user, "status")).isEqualTo("deleted");
        assertThat(column(user, "id")).isEqualTo(user.toString());
    }

    private UUID signedUp(String subject) {
        repo.provision(subject);
        UUID user = repo.findByAuthProviderRef(subject).orElseThrow().id();
        db.remember(user);
        return user;
    }

    @Test
    void purgeRecordsOnlyAHashOfTheSubjectAndTheTime() throws Exception {
        String subject = db.newSubject();
        Instant before = databaseTime();

        repo.purge(signedUp(subject));

        assertThat(repo.findDeletion(subject).orElseThrow()).isBetween(before, databaseTime());
        assertThat(db.jdbc()
                        .queryForObject(
                                "select count(*) from account_deletions where subject_hash = ?",
                                Integer.class,
                                sha256(subject)))
                .isEqualTo(1);
        assertThat(db.jdbc()
                        .queryForList(
                                "select column_name from information_schema.columns "
                                        + "where table_schema = current_schema() and table_name = 'account_deletions'",
                                String.class))
                .containsExactlyInAnyOrder("subject_hash", "deleted_at");
    }

    private static byte[] sha256(String text) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
    }

    /** An open contribution holds this lock on its author's row, through the foreign key. */
    private void holdLikeAnOpenContribution(UUID user) {
        db.jdbc().queryForList("select id from users where id = ? for key share", UUID.class, user);
    }

    @Test
    void aPurgeThatWaitsForTheUserRowRecordsATimeAfterTheWait() throws Exception {
        String subject = db.newSubject();
        UUID user = signedUp(subject);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Future<Boolean>> purge = new AtomicReference<>();
            Instant duringTheWait = db.transactions().execute(_ -> {
                holdLikeAnOpenContribution(user);
                purge.set(executor.submit(() -> db.transactions().execute(_ -> repo.purge(user))));
                db.awaitBlockedByThisTransaction(purge.get());
                return databaseTime();
            });

            assertThat(purge.get().get()).isTrue();
            assertThat(repo.findDeletion(subject).orElseThrow()).isAfter(duringTheWait);
        }
    }

    private Instant databaseTime() {
        return db.jdbc()
                .queryForObject("select clock_timestamp()", OffsetDateTime.class)
                .toInstant();
    }

    @Test
    void aPurgeNeverMovesTheRecordedDeletionTimeBack() throws Exception {
        String subject = db.newSubject();
        UUID user = signedUp(subject);
        db.jdbc()
                .update(
                        "insert into account_deletions (subject_hash, deleted_at) "
                                + "values (?, clock_timestamp() + interval '1 hour')",
                        sha256(subject));
        Instant recorded = repo.findDeletion(subject).orElseThrow();

        repo.purge(user);

        assertThat(repo.findDeletion(subject)).contains(recorded);
    }

    @Test
    void deletingANewAccountOfTheSameSubjectMovesTheTimeForward() {
        String subject = db.newSubject();
        repo.purge(signedUp(subject));
        Instant first = repo.findDeletion(subject).orElseThrow();

        repo.purge(signedUp(subject));

        assertThat(repo.findDeletion(subject).orElseThrow()).isAfter(first);
    }

    @Test
    void aRolledBackPurgeRecordsNoDeletion() {
        String subject = db.newSubject();
        UUID user = signedUp(subject);

        db.transactions().executeWithoutResult(status -> {
            repo.purge(user);
            status.setRollbackOnly();
        });

        assertThat(repo.findDeletion(subject)).isEmpty();
        assertThat(repo.findByAuthProviderRef(subject)).isPresent();
    }

    @Test
    void purgeRemovesTheCreditButKeepsTheSources() {
        UUID user = db.newUser();
        new PackEntryRepo(db.jdbc()).saveTerms(user, "my own speech", new Credit.Named("Rojda"));

        repo.purge(user);

        assertThat(db.jdbc()
                        .queryForObject(
                                "select sources || ' ' || credit_kind || ' ' || coalesce(credit_text, '-') "
                                        + "from volunteer_terms where user_id = ?",
                                String.class,
                                user))
                .isEqualTo("my own speech none -");
    }

    private PackEntryService packs() {
        AccountGuard accounts = new AccountGuard(new UserRepo(db.jdbc()), db.transactions());
        return new PackEntryService(new PackEntryRepo(db.jdbc()), accounts, Clock.systemUTC());
    }

    private User volunteer() {
        User user = new User(
                db.newUser(),
                "unused",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        packs().acceptTerms(user, "my own speech", new Credit.None());
        return user;
    }

    private Result<EntryError, PackEntry> add(User by, String language, String symbol) {
        var draft = new PackEntry.Sound(
                UUID.randomUUID(), language, by.id(), Instant.EPOCH, Optional.empty(), symbol, SoundClass.VOWEL, "av");
        return packs().save(by, draft);
    }

    private List<UUID> speakersOf(String language) {
        return db.jdbc()
                .queryForList("select user_id from language_speakers where language_code = ?", UUID.class, language);
    }

    @Test
    void afterTheOnlySpeakerIsPurgedTheNextSubmitterBecomesASpeaker() {
        String language = db.newLanguage();
        User gone = volunteer();
        add(gone, language, "a");
        repo.purge(gone.id());
        User next = volunteer();

        assertThat(add(next, language, "e")).isInstanceOf(Result.Ok.class);

        assertThat(speakersOf(language)).containsExactlyInAnyOrder(gone.id(), next.id());
    }

    @Test
    void aLanguageWithOneActiveSpeakerLeftStillRefusesStrangers() {
        String language = db.newLanguage();
        User gone = volunteer();
        add(gone, language, "a");
        new PackEntryRepo(db.jdbc()).addSpeaker(language, volunteer().id());
        repo.purge(gone.id());

        assertThat(add(volunteer(), language, "e")).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(new PackEntryRepo(db.jdbc()).isSpeaker(language, gone.id())).isFalse();
    }

    private void setStatus(User user, String status) {
        db.jdbc().update("update users set status = ?::user_status where id = ?", status, user.id());
    }

    @Test
    void aLanguageWhoseOnlySpeakerIsSuspendedAcceptsEntries() {
        String language = db.newLanguage();
        User suspended = volunteer();
        add(suspended, language, "a");
        setStatus(suspended, "suspended");
        User next = volunteer();

        assertThat(add(next, language, "e")).isInstanceOf(Result.Ok.class);

        assertThat(speakersOf(language)).containsExactlyInAnyOrder(suspended.id(), next.id());
    }

    @Test
    void aLanguageWithOneSuspendedAndOneActiveSpeakerStillRefusesStrangers() {
        String language = db.newLanguage();
        User suspended = volunteer();
        add(suspended, language, "a");
        User active = volunteer();
        var speakers = new PackEntryRepo(db.jdbc());
        speakers.addSpeaker(language, active.id());
        setStatus(suspended, "suspended");

        assertThat(add(volunteer(), language, "e")).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(speakers.isSpeaker(language, suspended.id())).isFalse();
        assertThat(speakers.isSpeaker(language, active.id())).isTrue();
    }

    @Test
    void aReinstatedSpeakerCountsAgain() {
        String language = db.newLanguage();
        User reinstated = volunteer();
        add(reinstated, language, "a");
        setStatus(reinstated, "suspended");
        var speakers = new PackEntryRepo(db.jdbc());
        assertThat(speakers.hasSpeaker(language)).isFalse();

        setStatus(reinstated, "active");

        assertThat(speakers.isSpeaker(language, reinstated.id())).isTrue();
        assertThat(add(volunteer(), language, "e")).isEqualTo(Result.err(new EntryError.NotASpeaker()));
    }

    @Test
    void termsAcceptedWhileAPurgeIsOpenKeepNoCredit() throws Exception {
        UUID user = db.newUser();
        var terms = new PackEntryRepo(db.jdbc());

        boolean stored = whileHeld(
                () -> repo.purge(user), () -> terms.saveTerms(user, "my own speech", new Credit.Named("Rojda")));

        assertThat(stored).isFalse();
        assertThat(creditedRows(user)).isZero();
    }

    @Test
    void aPurgeThatWaitsForNewTermsRemovesTheirCredit() throws Exception {
        UUID user = db.newUser();
        var terms = new PackEntryRepo(db.jdbc());

        boolean purged = whileHeld(
                () -> terms.saveTerms(user, "my own speech", new Credit.Named("Rojda")),
                () -> db.transactions().execute(status -> repo.purge(user)));

        assertThat(purged).isTrue();
        assertThat(creditedRows(user)).isZero();
    }

    private int creditedRows(UUID user) {
        return db.jdbc()
                .queryForObject(
                        "select count(*) from volunteer_terms "
                                + "where user_id = ? and (credit_kind <> 'none' or credit_text is not null)",
                        Integer.class,
                        user);
    }

    /** Commits {@code first} only once {@code second}, on another connection, waits for its locks. */
    private <T> T whileHeld(Runnable first, Callable<T> second) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<T> waiting = db.transactions().execute(status -> {
                first.run();
                Future<T> later = executor.submit(second);
                db.awaitBlockedByThisTransaction(later);
                return later;
            });
            return waiting.get();
        }
    }

    @Test
    void purgeReturnsFalseForAnUnknownUser() {
        assertThat(repo.purge(UUID.randomUUID())).isFalse();
    }

    @Test
    void purgingTwiceIsHarmless() {
        UUID user = userWithDetails();

        repo.purge(user);

        assertThat(repo.purge(user)).isTrue();
        assertThat(column(user, "status")).isEqualTo("deleted");
    }
}
