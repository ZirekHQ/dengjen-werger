package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PackValueChecksIT {
    private final List<UUID> users = new ArrayList<>();
    private ItFixture db;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open("pack-value-checks-it");
        language = db.newLanguage();
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.jdbc().update("delete from pack_entries where language_code = ?", language);
            users.forEach(user -> db.jdbc().update("delete from volunteer_terms where user_id = ?", user));
            db.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\t", "\n"})
    void refusesABlankKey(String blank) {
        assertThatThrownBy(() -> insertSound(blank)).hasStackTraceContaining("pack_entries_key_not_blank");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t", "\n"})
    void refusesABlankSoundInASpelling(String blank) {
        assertThatThrownBy(() -> insertSpelling("a", blank)).hasStackTraceContaining("pack_entries_no_blank_sound");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\t", "\n"})
    void refusesABlankCreditText(String blank) {
        for (String kind : List.of("named", "alias")) {
            assertThatThrownBy(() -> insertTerms(kind, blank))
                    .hasStackTraceContaining("volunteer_terms_credit_text_not_blank");
        }
    }

    @Test
    void acceptsNonBlankValues() {
        assertThatCode(() -> {
                    insertSound(" a ");
                    insertSpelling("a", "b");
                    insertTerms("named", "Baran Azad");
                    insertTerms("alias", "baran");
                    insertTerms("none", null);
                })
                .doesNotThrowAnyException();
    }

    // pg_dump output empties search_path before it copies the rows back, and the CHECKs run during that copy.
    @Test
    void aDumpedSpellingEntryCanBeRestoredWithAnEmptySearchPath() {
        UUID submitter = newUser();

        assertThatCode(() -> db.transactions().executeWithoutResult(status -> {
                    db.jdbc().execute("set local search_path = ''");
                    db.jdbc()
                            .update(
                                    "insert into public.pack_entries (language_code, kind, key, sounds, "
                                            + "example_written, example_said, submitter_id) "
                                            + "values (?, 'spelling', 'av', array['a'], 'av', array['a'], ?)",
                                    language,
                                    submitter);
                }))
                .doesNotThrowAnyException();
    }

    private void insertSound(String key) {
        db.jdbc()
                .update(
                        "insert into pack_entries (language_code, kind, key, sound_class, example_word, submitter_id) "
                                + "values (?, 'sound', ?, 'vowel', 'av', ?)",
                        language,
                        key,
                        newUser());
    }

    private void insertSpelling(String first, String second) {
        db.jdbc()
                .update(
                        "insert into pack_entries "
                                + "(language_code, kind, key, sounds, example_written, example_said, submitter_id) "
                                + "values (?, 'spelling', 'av', array[?, ?], 'av', array['a'], ?)",
                        language,
                        first,
                        second,
                        newUser());
    }

    private void insertTerms(String kind, String creditText) {
        db.jdbc()
                .update(
                        "insert into volunteer_terms (user_id, sources, credit_kind, credit_text) "
                                + "values (?, 'own knowledge', ?::credit_kind, ?)",
                        newUser(),
                        kind,
                        creditText);
    }

    private UUID newUser() {
        UUID user = db.newUser();
        users.add(user);
        return user;
    }
}
