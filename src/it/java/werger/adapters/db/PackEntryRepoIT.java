package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.SoundClass;

class PackEntryRepoIT {
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    private ItFixture db;
    private PackEntryRepo repo;
    private UUID user;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open("pack-entry-repo-it");
        repo = new PackEntryRepo(db.jdbc());
        user = db.newUser();
        language = db.newLanguage();
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private PackEntry.Sound sound(String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(), language, user, NOW, Optional.of("note"), symbol, SoundClass.VOWEL, "av");
    }

    private PackEntry.Spelling spelling(String letters) {
        return new PackEntry.Spelling(
                UUID.randomUUID(), language, user, NOW, Optional.empty(), letters, List.of("a"), "av", List.of("a"));
    }

    private void insertRaw(String kind, String key, String status) {
        db.jdbc()
                .update(
                        "insert into pack_entries (language_code, kind, key, sound_class, example_word, submitter_id, "
                                + "status) values (?, ?::pack_entry_kind, ?, 'vowel', 'av', ?, ?::pack_entry_status)",
                        language,
                        kind,
                        key,
                        user,
                        status);
    }

    @Test
    void bothKindsAreReadBackAsStored() {
        PackEntry sound = sound("a");
        PackEntry spelling = spelling("a");

        assertThat(repo.insertIfFree(sound)).isTrue();
        assertThat(repo.insertIfFree(spelling)).isTrue();

        assertThat(repo.list(language))
                .containsExactlyInAnyOrder(
                        new EntryView(sound, PackEntryStatus.PENDING_REVIEW),
                        new EntryView(spelling, PackEntryStatus.PENDING_REVIEW));
        assertThat(repo.find(sound.id())).contains(new EntryView(sound, PackEntryStatus.PENDING_REVIEW));
    }

    @Test
    void oneLiveEntryPerLanguageKindAndKey() {
        insertRaw("sound", "a", "rejected");
        insertRaw("sound", "a", "superseded");
        insertRaw("sound", "a", "approved");

        assertThat(repo.insertIfFree(sound("a"))).isFalse();
        assertThatThrownBy(() -> insertRaw("sound", "a", "pending_review"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aRowWhosePayloadDoesNotMatchItsKindIsRefused() {
        assertThatThrownBy(() -> insertRaw("spelling", "a", "pending_review"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aWithdrawalHidesTheEntryButNeverALandedOne() {
        PackEntry pending = sound("a");
        PackEntry landed = sound("e");
        repo.insertIfFree(pending);
        repo.insertIfFree(landed);
        db.jdbc().update("update pack_entries set status = 'landed', landed = true where id = ?", landed.id());

        assertThat(repo.withdraw(pending.id())).isTrue();
        assertThat(repo.withdraw(pending.id())).isFalse();
        assertThat(repo.withdraw(landed.id())).isFalse();
        assertThat(repo.list(language)).containsExactly(new EntryView(landed, PackEntryStatus.LANDED));
        assertThat(repo.supersede(landed.id())).isTrue();
    }

    @Test
    void theTermsAreReplacedOnASecondAcceptance() {
        assertThat(repo.hasTerms(user)).isFalse();

        repo.saveTerms(user, "my own speech", new Credit.Named("Rojda"));
        repo.saveTerms(user, "a dictionary", new Credit.None());

        assertThat(repo.hasTerms(user)).isTrue();
        assertThat(db.jdbc()
                        .queryForObject(
                                "select sources || ' ' || credit_kind || ' ' || coalesce(credit_text, '-') "
                                        + "from volunteer_terms where user_id = ?",
                                String.class,
                                user))
                .isEqualTo("a dictionary none -");
    }

    @Test
    void aLanguageIsCreatedOnceWithItsCreator() {
        String code = createUnusedLanguage();

        assertThat(repo.createLanguage(new Language(code, "Again"), user)).isFalse();
        assertThat(repo.lockLanguage(code)).isTrue();
        assertThat(repo.lockLanguage("x-missing")).isFalse();
    }

    private String createUnusedLanguage() {
        for (int attempt = 0; attempt < 50; attempt++) {
            // ISO 639-3 reserves qaa to qtz for local use, so no real language is touched.
            String code = "q" + (char) ('a' + ThreadLocalRandom.current().nextInt(20))
                    + (char) ('a' + ThreadLocalRandom.current().nextInt(26));
            if (repo.createLanguage(new Language(code, "Example"), user)) {
                return code;
            }
        }
        throw new AssertionError("no unused local-use language code in 50 attempts");
    }
}
