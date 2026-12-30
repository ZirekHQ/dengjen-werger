package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.spelling;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import werger.domain.PackEntry;

/** The rules repeat eDeng's word list loader, {@code crates/edeng/src/lexicon.rs}. */
@ExtendWith(OutputCaptureExtension.class)
class WordRulesTest {
    private static final String MANIFEST = """
            # A comment, and tables Werger does not know.
            schema = 1
            source = 'literal "quoted"'

            [inventory]
            vowels = ["a", "aː"]
            consonants = [
              "k", # a comment inside
              "t͡ʃ",
            ]

            [fold]
            alphabet = "AKḲ'-"
            map = { "’" = "'", "Q" = "k" }

            [tokens]
            joiners = "-’"
            comma = ","

            [[pass]]
            type = "letters"

            [[pass.rule]]
            match = "a"
            sounds = "a"
            examples = [["a", "a"]]

            [[data]]
            file = "volunteers.tsv"
            licence = "CC0-1.0"
            source = "volunteers"
            """;

    private final WordRules rules = WordRules.of(MANIFEST).orElseThrow();

    @Test
    void aManifestThatDoesNotParseIsLoggedByTypeWithoutItsContent(CapturedOutput output) {
        assertThat(WordRules.of("private-word = [")).isEmpty();

        assertThat(output).contains("WARN", "Exception").doesNotContain("private-word");
    }

    private boolean takes(String written, String... said) {
        return rules.takes(entry(written, said));
    }

    private static PackEntry.Spelling entry(String written, String... said) {
        return spelling("k", List.of("k"), written, List.of(said));
    }

    private boolean same(String one, String other) {
        return rules.key(entry(one, "a")).equals(rules.key(entry(other, "a")));
    }

    @Test
    void a_manifest_that_does_not_name_its_sounds_gives_no_rules() {
        assertThat(WordRules.of("schema = 1\n")).isEmpty();
        assertThat(WordRules.of("not toml [")).isEmpty();
    }

    @Test
    void a_word_of_the_letters_of_the_pack_is_taken() {
        assertThat(takes("ka", "k", "ˈa")).isTrue();
        assertThat(takes("Ka", "k", "aː", " ", "t͡ʃ", "a")).isTrue();
        assertThat(takes("qa", "k", "a")).isTrue();
        assertThat(takes("ḳa", "k", "a")).isTrue();
        assertThat(takes("ka-ka", "k", "a")).isTrue();
        assertThat(takes("ka’a", "k", "a")).isTrue();
    }

    @Test
    void a_written_text_that_is_not_one_word_is_refused() {
        for (String written : new String[] {"ka ka", "-ka", "ka-", "ka'a", "k1", "ka.", "λa", "k".repeat(65), ""}) {
            assertThat(takes(written, "a")).as(written).isFalse();
        }
        assertThat(takes("k".repeat(64), "a")).isTrue();
    }

    @Test
    void a_reading_the_sounds_do_not_make_is_refused() {
        assertThat(takes("ka")).isFalse();
        assertThat(takes("ka", " ")).isFalse();
        assertThat(takes("ka", "o")).isFalse();
        assertThat(takes("ka", "ˈk")).isFalse();
        assertThat(takes("ka", "a\t", "k")).isFalse();
        assertThat(takes("ka", "a".repeat(127))).isFalse();
        assertThat(takes("ka", "a".repeat(126))).isTrue();
    }

    @Test
    void a_text_that_must_not_be_published_is_refused() {
        WordRules dotted = WordRules.of(
                        "[inventory]\nvowels = [\"a\"]\nconsonants = [\"@\", \".\"]\n[fold]\nalphabet = \"a@.\"\nmap = {}\n")
                .orElseThrow();

        assertThat(dotted.takes(entry("a", "a@a.a"))).isFalse();
        assertThat(takes("REPLACE:ka", "a")).isFalse();
    }

    @Test
    void lowercase_words_are_compared_as_the_pack_folds_them() {
        assertThat(same("ka", "kâ")).isTrue();
        assertThat(same("ka", "qa")).isTrue();
        assertThat(same("ka’a", "ka'a")).isTrue();
        assertThat(same("kạ", "kạ")).isTrue();
        assertThat(same("ḳa", "ka")).isFalse();
    }

    @Test
    void a_capitalized_word_matches_its_own_spelling_only() {
        assertThat(same("Ka", "ka")).isFalse();
        assertThat(same("Ka", "KA")).isFalse();
        assertThat(same("Ka", "Kâ")).isFalse();
        assertThat(same("Kâ", "Kâ")).isTrue();
        assertThat(same("Ka’a", "Ka'a")).isTrue();
    }

    @Test
    void without_a_fold_section_every_letter_counts_and_no_mark_joins_words() {
        WordRules plain =
                WordRules.of("[inventory]\nvowels = [\"a\"]\nconsonants = []\n").orElseThrow();

        assertThat(plain.takes(entry("λa", "a"))).isTrue();
        assertThat(plain.takes(entry("a-a", "a"))).isFalse();
        assertThat(plain.key(entry("a", "a"))).isNotEqualTo(plain.key(entry("á", "a")));
    }
}
