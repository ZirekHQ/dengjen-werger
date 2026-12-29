package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.consonant;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;

class PackFileTest {
    private static final Language ZXX = new Language("zxx", "No language");
    // crates/edeng-template/pack/language.toml of eDeng.
    private static final String TEMPLATE = """
            schema = 1
            min_engine = "0.2.0-alpha.1"
            language = "zxx"
            inventory_version = 1
            licence = "MPL-2.0"
            source = "REPLACE: name the public sources of these sounds and rules"

            [inventory]
            vowels = ["a"]
            consonants = []

            [fold]
            alphabet = "a"
            map = {}

            [[pass]]
            type = "letters"

            [[pass.rule]]
            match = "a"
            sounds = "a"
            examples = [["a", "a"]]
            """;

    private static String render(List<String> sources, PackEntry... entries) {
        List<EntryView> views = Stream.of(entries)
                .map(entry -> new EntryView(entry, PackEntryStatus.APPROVED))
                .toList();
        return PackFile.render(ZXX, views, sources);
    }

    private static String render(PackEntry... entries) {
        return render(List.of("my grandmother"), entries);
    }

    @Test
    void render_of_the_template_entries_equals_the_template_file_but_for_licence_and_source() {
        String expected = TEMPLATE.replace("licence = \"MPL-2.0\"", "licence = \"CC0-1.0\"")
                .replace("REPLACE: name the public sources of these sounds and rules", "my grandmother");

        assertThat(render(vowel("a"), spelling("a", "a"))).isEqualTo(expected);
    }

    @Test
    void same_entries_in_another_order_render_the_same_bytes() {
        PackEntry[] entries = {
            vowel("a"), vowel("e"), consonant("v"), spelling("av", "v"), spelling("a", "a"), spelling("e", "e")
        };
        String first = render(List.of("b book", "a book"), entries);
        Collections.reverse(java.util.Arrays.asList(entries));

        assertThat(render(List.of("a book", "b book", "a book"), entries)).isEqualTo(first);
        assertThat(first)
                .contains("vowels = [\"a\", \"e\"]", "source = \"a book; b book\"", "alphabet = \"aev\"")
                .containsSubsequence("match = \"a\"", "match = \"av\"", "match = \"e\"");
    }

    @Test
    void toml_special_characters_in_an_example_are_escaped() {
        String file = render(
                List.of("a \"book\"\n\\ here\u007f"),
                vowel("a"),
                spelling("a\"", List.of("a"), "q\"\\\n\t\r\b\f\u0001", List.of("a")));

        assertThat(file)
                .contains("match = \"a\\\"\"")
                .contains("examples = [[\"q\\\"\\\\\\n\\t\\r\\b\\f\\u0001\", \"a\"]]")
                .contains("source = \"a \\\"book\\\"\\n\\\\ here\\u007F\"");
    }

    @Test
    void a_spelling_waits_until_every_sound_it_names_is_in_the_inventory() {
        String file = render(
                vowel("a"),
                spelling("b", "b"),
                spelling("ab", List.of("a"), "ab", List.of("a", "b")),
                spelling("a", "a"));

        assertThat(file).contains("match = \"a\"").doesNotContain("match = \"b\"", "match = \"ab\"");
    }

    @Test
    void a_stress_mark_is_allowed_before_a_vowel_only() {
        String file = render(
                vowel("a"),
                consonant("t"),
                spelling("ta", List.of("t", "ˈa"), "ta", List.of("t", "ˌa")),
                spelling("at", List.of("a"), "at", List.of("a", "ˈt")));

        assertThat(file).contains("sounds = \"tˈa\"", "[\"ta\", \"tˌa\"]").doesNotContain("match = \"at\"");
    }

    @Test
    void what_the_loader_would_refuse_is_left_out() {
        String file = render(
                vowel("a"),
                vowel("ˈo"),
                vowel("#"),
                vowel("u u"),
                vowel("abcdefghijklmnopq"),
                consonant("bc"),
                consonant("ab"),
                spelling("abcdefghijklmnopq", "a"),
                spelling("x", List.of("a", "bc"), "x", List.of("a")),
                spelling("y", List.of("a"), "REPLACE: y", List.of("a")));

        assertThat(file)
                .contains("vowels = [\"a\"]", "consonants = [\"ab\", \"bc\"]", "alphabet = \"\"")
                .doesNotContain("[[pass.rule]]");
    }

    @Test
    void a_source_the_eDeng_audit_would_refuse_is_left_out() {
        List<String> refused = List.of("REPLACE me", " - replace this", "--", "see REPLACE: here");

        assertThat(render(Stream.concat(refused.stream(), Stream.of("a book")).toList(), vowel("a")))
                .contains("source = \"a book\"");
        assertThat(render(refused, vowel("a"))).contains("source = \"Knowledge of volunteers on Werger\"");
    }

    @Test
    void the_alphabet_holds_the_lowercased_letters_of_every_rule() {
        assertThat(render(vowel("a"), spelling("Şa", "a"))).contains("alphabet = \"aş\"", "match = \"Şa\"");
    }
}
