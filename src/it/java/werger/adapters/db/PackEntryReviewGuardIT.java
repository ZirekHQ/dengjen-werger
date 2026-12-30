package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

class PackEntryReviewGuardIT {
    private static final String SELF_REVIEW = "reviewer cannot review their own pack entry";

    private ItFixture db;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open("pack-entry-guard-it");
        language = db.newLanguage();
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.jdbc()
                    .update(
                            "delete from pack_entry_reviews where entry_id in "
                                    + "(select id from pack_entries where language_code = ?)",
                            language);
            db.jdbc().update("delete from pack_entries where language_code = ?", language);
            db.close();
        }
    }

    @Test
    void acceptsAReviewByAnotherUser() {
        UUID entry = newEntry(db.newUser());

        review(entry, db.newUser());

        assertThat(db.jdbc()
                        .queryForObject(
                                "select count(*) from pack_entry_reviews where entry_id = ?", Integer.class, entry))
                .isEqualTo(1);
    }

    @Test
    void rejectsInsertingASelfReview() {
        UUID submitter = db.newUser();
        UUID entry = newEntry(submitter);

        assertThatThrownBy(() -> review(entry, submitter)).hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsChangingTheReviewerToTheSubmitter() {
        UUID submitter = db.newUser();
        UUID entry = newEntry(submitter);
        review(entry, db.newUser());

        assertThatThrownBy(() -> db.jdbc()
                        .update("update pack_entry_reviews set reviewer_id = ? where entry_id = ?", submitter, entry))
                .hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsMovingAReviewToTheReviewersOwnEntry() {
        UUID reviewer = db.newUser();
        UUID reviewed = newEntry(db.newUser());
        UUID own = newEntry(reviewer);
        review(reviewed, reviewer);

        assertThatThrownBy(() -> db.jdbc()
                        .update("update pack_entry_reviews set entry_id = ? where entry_id = ?", own, reviewed))
                .hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsMakingTheReviewerTheSubmitter() {
        UUID reviewer = db.newUser();
        UUID entry = newEntry(db.newUser());
        review(entry, reviewer);

        assertThatThrownBy(() -> resubmit(entry, reviewer)).hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsASubmitterChangeThatRacesTheirReview() {
        UUID reviewer = db.newUser();
        UUID entry = newEntry(db.newUser());

        CompletableFuture<Void> change = db.transactions().execute(status -> {
            review(entry, reviewer);
            return assertBlocked(() -> resubmit(entry, reviewer));
        });

        assertThatThrownBy(change::join)
                .hasCauseInstanceOf(DataAccessException.class)
                .hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsAReviewThatRacesTheSubmitterChange() {
        UUID reviewer = db.newUser();
        UUID entry = newEntry(db.newUser());

        CompletableFuture<Void> insert = db.transactions().execute(status -> {
            resubmit(entry, reviewer);
            return assertBlocked(() -> review(entry, reviewer));
        });

        assertThatThrownBy(insert::join)
                .hasCauseInstanceOf(DataAccessException.class)
                .hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void aSecondReviewWaitsAndFailsAsADuplicateWhileTheFirstUpdatesTheStatus() {
        UUID entry = newEntry(db.newUser());
        UUID first = db.newUser();
        UUID second = db.newUser();

        CompletableFuture<Void> duplicate = db.transactions().execute(status -> {
            review(entry, first);
            CompletableFuture<Void> waiting = assertBlocked(() -> review(entry, second));
            db.jdbc().update("update pack_entries set status = 'approved' where id = ?", entry);
            return waiting;
        });

        assertThatThrownBy(duplicate::join).hasCauseInstanceOf(DuplicateKeyException.class);
        assertThat(db.jdbc().queryForObject("select status::text from pack_entries where id = ?", String.class, entry))
                .isEqualTo("approved");
    }

    @Test
    void rejectsAReviewByTheSubmitterOfAReplacedEntry() {
        UUID author = db.newUser();
        UUID edit = replacing(replacing(newEntry(author), db.newUser()), db.newUser());

        assertThatThrownBy(() -> review(edit, author)).hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsMakingAReviewedEntryReplaceTheReviewersEntry() {
        UUID reviewer = db.newUser();
        UUID old = newEntry(reviewer);
        UUID entry = newEntry(db.newUser());
        review(entry, reviewer);

        assertThatThrownBy(() -> supersedes(entry, old)).hasStackTraceContaining(SELF_REVIEW);
    }

    @Test
    void rejectsMakingTheReviewerTheSubmitterOfAReplacedEntry() {
        UUID reviewer = db.newUser();
        UUID old = newEntry(db.newUser());
        review(replacing(old, db.newUser()), reviewer);

        assertThatThrownBy(() -> resubmit(old, reviewer)).hasStackTraceContaining(SELF_REVIEW);
    }

    private UUID replacing(UUID old, UUID submitter) {
        UUID entry = newEntry(submitter);
        supersedes(entry, old);
        return entry;
    }

    private void supersedes(UUID entry, UUID old) {
        db.jdbc().update("update pack_entries set supersedes = ? where id = ?", old, entry);
    }

    /** Starts {@code write} on its own connection and returns once Postgres reports it waiting for a lock. */
    private CompletableFuture<Void> assertBlocked(Runnable write) {
        CompletableFuture<Integer> backend = new CompletableFuture<>();
        CompletableFuture<Void> running =
                CompletableFuture.runAsync(() -> db.transactions().executeWithoutResult(status -> {
                    backend.complete(db.jdbc().queryForObject("select pg_backend_pid()", Integer.class));
                    write.run();
                }));
        int pid = backend.orTimeout(30, TimeUnit.SECONDS).join();
        // Awaitility polls on its own thread, so outside the open transaction and its cached statistics snapshot.
        await().atMost(Duration.ofSeconds(30)).until(() -> running.isDone() || isWaitingForALock(pid));
        assertThat(running).isNotDone();
        return running;
    }

    private boolean isWaitingForALock(int pid) {
        return db.jdbc()
                        .queryForObject(
                                "select count(*) from pg_stat_activity where pid = ? and wait_event_type = 'Lock'",
                                Integer.class,
                                pid)
                > 0;
    }

    private UUID newEntry(UUID submitter) {
        UUID id = UUID.randomUUID();
        db.jdbc()
                .update(
                        "insert into pack_entries (id, language_code, kind, key, sound_class, example_word, submitter_id) "
                                + "values (?, ?, 'sound', ?, 'vowel', 'av', ?)",
                        id,
                        language,
                        id.toString(),
                        submitter);
        return id;
    }

    private void review(UUID entry, UUID reviewer) {
        db.jdbc()
                .update(
                        "insert into pack_entry_reviews (entry_id, reviewer_id, verdict) values (?, ?, 'approved')",
                        entry,
                        reviewer);
    }

    private void resubmit(UUID entry, UUID submitter) {
        db.jdbc().update("update pack_entries set submitter_id = ? where id = ?", submitter, entry);
    }
}
