package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.ListedLanguage;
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
    void aLeftOutEntryNamesTheOtherOnlyWhileThatIsStillTrue() {
        PackEntry.Spelling out = spelling("a");
        PackEntry.Spelling holder = spelling("b");
        repo.insertIfFree(out);
        repo.insertIfFree(holder);
        repo.storeLeftOut(language, Map.of(out.id(), holder.id()));
        assertThat(repo.leftOut(language)).containsExactly(Map.entry(out.id(), holder.id()));
        Optional<EntryView.Holder> named = Optional.of(new EntryView.Holder("b", "av"));

        assertThat(holderOf(out, "status = 'approved'", holder, "status = 'approved'"))
                .isEqualTo(named);
        String oneSpeaker = "status = 'one_speaker', one_speaker = true, overridden_by = submitter_id";
        assertThat(holderOf(out, oneSpeaker, holder, "status = 'landed', landed = true"))
                .isEqualTo(named);
        assertThat(holderOf(out, "status = 'approved'", holder, oneSpeaker)).isEqualTo(named);
        String openChange = "status = 'superseded', superseded_from = 'approved', landed = true";
        assertThat(holderOf(out, "status = 'approved'", holder, openChange)).isEqualTo(named);
        for (String gone : List.of(
                "status = 'pending_review'",
                "status = 'rejected'",
                "status = 'superseded'",
                "status = 'superseded', superseded_from = 'approved'",
                "status = 'superseded', superseded_from = 'rejected', landed = true")) {
            assertThat(holderOf(out, "status = 'approved'", holder, gone))
                    .as(gone)
                    .isEmpty();
        }
        for (String unconfirmed :
                List.of("status = 'pending_review'", "status = 'rejected'", "status = 'approved', landed = true")) {
            assertThat(holderOf(out, unconfirmed, holder, "status = 'approved'"))
                    .as(unconfirmed)
                    .isEmpty();
        }

        repo.storeLeftOut(language, Map.of());
        assertThat(repo.leftOut(language)).isEmpty();
    }

    private Optional<EntryView.Holder> holderOf(PackEntry out, String outState, PackEntry holder, String holderState) {
        setState(holder, holderState);
        setState(out, outState);
        return repo.list(language).stream()
                .filter(view -> view.entry().id().equals(out.id()))
                .findFirst()
                .orElseThrow()
                .holder();
    }

    private void setState(PackEntry entry, String state) {
        db.jdbc().update("""
                update pack_entries
                set status = 'approved', superseded_from = null, landed = false, one_speaker = false, overridden_by = null
                where id = ?
                """, entry.id());
        db.jdbc().update("update pack_entries set " + state + " where id = ?", entry.id());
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
    void theTermsComeBackForEachCreditAsStored() {
        for (Credit credit : List.of(new Credit.Named("Rojda"), new Credit.Alias("Zana"), new Credit.None())) {
            repo.saveTerms(user, "my own speech", credit);

            assertThat(repo.terms(user)).contains(new Contributor(user, "my own speech", credit));
        }
    }

    @Test
    void anotherUsersTermsAreNotShown() {
        UUID other = db.newUser();
        repo.saveTerms(other, "their speech", new Credit.Named("Rojda"));

        assertThat(repo.terms(user)).isEmpty();

        repo.saveTerms(user, "my own speech", new Credit.None());
        assertThat(repo.terms(user)).contains(new Contributor(user, "my own speech", new Credit.None()));
        assertThat(repo.terms(other)).contains(new Contributor(other, "their speech", new Credit.Named("Rojda")));
    }

    private String languageNamed(String name) {
        String code = db.newLanguage();
        db.jdbc().update("update languages set name = ? where code = ?", name, code);
        return code;
    }

    @Test
    void theLanguagesComeByNameThenCodeAndSayWhichTheUserSpeaks() {
        List<String> twins =
                Stream.of(languageNamed("it-b"), languageNamed("it-b")).sorted().toList();
        String first = languageNamed("it-a");
        repo.addSpeaker(twins.getFirst(), user);
        repo.addSpeaker(twins.getLast(), db.newUser());

        List<String> mine = List.of(first, twins.getFirst(), twins.getLast());
        assertThat(repo.languages(user).stream().filter(listed -> mine.contains(listed.code())))
                .containsExactly(
                        new ListedLanguage(first, "it-a", false),
                        new ListedLanguage(twins.getFirst(), "it-b", true),
                        new ListedLanguage(twins.getLast(), "it-b", false));
    }

    @Test
    void aSuspendedUserSpeaksNoLanguage() {
        repo.addSpeaker(language, user);
        db.jdbc().update("update users set status = 'suspended' where id = ?", user);

        assertThat(repo.languages(user))
                .filteredOn(listed -> listed.code().equals(language))
                .extracting(ListedLanguage::speaker)
                .containsExactly(false);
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
