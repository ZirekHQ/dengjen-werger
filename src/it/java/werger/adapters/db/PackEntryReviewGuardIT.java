package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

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

    /** Starts {@code write} on its own connection and requires it to wait for the open transaction. */
    private static CompletableFuture<Void> assertBlocked(Runnable write) {
        CompletableFuture<Void> running = CompletableFuture.runAsync(write);
        assertThatThrownBy(() -> running.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
        return running;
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
