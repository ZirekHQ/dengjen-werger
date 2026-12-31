package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.consonant;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.util.ArrayList;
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
        return PackFile.render(ZXX, views, sources).orElseThrow();
    }

    private static PackEntry.Spelling submittedLater(PackEntry.Spelling s) {
        return new PackEntry.Spelling(
                s.id(),
                s.language(),
                s.submitter(),
                s.submittedAt().plusSeconds(1),
                s.note(),
                s.letters(),
                s.sounds(),
                s.exampleWritten(),
                s.exampleSaid());
    }

    private static boolean proposable(PackEntry... entries) {
        List<EntryView> views = Stream.of(entries)
                .map(entry -> new EntryView(entry, PackEntryStatus.APPROVED))
                .toList();
        return PackFile.render(ZXX, views, List.of()).isPresent();
    }

    private static String render(PackEntry... entries) {
        return render(List.of("my grandmother"), entries);
    }

    @Test
    void omitted_names_what_no_pack_keeps_and_not_a_superseded_spelling() {
        PackEntry.Spelling earlier = spelling("a", "a");
        List<PackEntry> entries =
                List.of(vowel("a"), consonant("ˈa"), earlier, submittedLater(earlier), spelling("x", "q"));

        assertThat(PackFile.omitted(entries)).containsExactly(1, 4);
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
                spelling("y", List.of("a"), "REPLACE: y", List.of("a")),
                vowel("REPLACE:"),
                spelling("a", "a"));

        assertThat(file)
                .contains("vowels = [\"a\"]", "consonants = [\"ab\", \"bc\"]", "alphabet = \"a\"", "match = \"a\"")
                .containsOnlyOnce("[[pass.rule]]");
    }

    @Test
    void there_is_no_pack_without_a_kept_spelling() {
        assertThat(proposable()).isFalse();
        assertThat(proposable(vowel("a"))).isFalse();
        assertThat(proposable(vowel("a"), spelling("b", "b"))).isFalse();
        assertThat(proposable(vowel("a"), spelling("a", "a"))).isTrue();
    }

    @Test
    void an_entry_whose_rendered_text_holds_an_email_address_is_left_out() {
        String file = render(
                vowel("a"),
                consonant("me@example.org"),
                consonant("@"),
                consonant("example.org"),
                spelling("x@example.org", "a"),
                spelling("b", List.of("a"), "write me@example.org", List.of("a")),
                spelling("c", List.of("a", "@", "example.org"), "c", List.of("a")),
                spelling("d", List.of("a"), "d", List.of("a", "@", "example.org")),
                spelling("a", "a"));

        assertThat(file)
                .doesNotContain("me@example", "x@example", "@example.org")
                .containsOnlyOnce("[[pass.rule]]");
    }

    @Test
    void an_at_sign_used_as_a_letter_is_published() {
        String file =
                render(vowel("a"), consonant("@"), spelling("a@a", List.of("a", "@", "a"), "tod@s.", List.of("a")));

        assertThat(file).contains("a@a", "tod@s.");
    }

    @Test
    void a_source_that_is_only_an_email_address_names_no_source() {
        assertThat(render(List.of("[email removed]", " - [email removed]"), vowel("a"), spelling("a", "a")))
                .contains("source = \"Knowledge of volunteers on Werger\"");
    }

    @Test
    void sources_are_split_into_their_parts_and_each_part_is_named_once() {
        assertThat(render(List.of("b; a", "a; c"), vowel("a"), spelling("a", "a")))
                .contains("source = \"a; b; c\"");
    }

    @Test
    void spellings_that_differ_in_case_only_give_the_rule_submitted_last() {
        PackEntry.Spelling upper = spelling("A", "e");
        PackEntry.Spelling lower = submittedLater(spelling("a", "a"));

        String file = render(vowel("a"), vowel("e"), lower, upper);

        assertThat(file)
                .contains("match = \"a\"", "alphabet = \"a\"")
                .containsOnlyOnce("[[pass.rule]]")
                .isEqualTo(render(vowel("e"), vowel("a"), upper, lower));
    }

    @Test
    void a_rule_has_as_many_sounds_as_the_longest_symbols_split_it_into() {
        List<String> merging = new ArrayList<>(Collections.nCopies(8, List.of("t", "s")).stream()
                .flatMap(List::stream)
                .toList());
        merging.add("t");
        List<String> splitting = Collections.nCopies(6, List.of("a", "bcd")).stream()
                .flatMap(List::stream)
                .toList();

        String file = render(
                vowel("a"),
                consonant("t"),
                consonant("s"),
                consonant("ts"),
                consonant("ab"),
                consonant("c"),
                consonant("d"),
                consonant("bcd"),
                spelling("m", merging, "m", List.of("a")),
                spelling("n", splitting, "n", List.of("a")));

        assertThat(file).contains("match = \"m\"").doesNotContain("match = \"n\"");
    }

    @Test
    void a_source_the_eDeng_audit_would_refuse_is_left_out() {
        List<String> refused = List.of("REPLACE me", " - replace this", "--", "see REPLACE: here");

        assertThat(render(
                        Stream.concat(refused.stream(), Stream.of("a book")).toList(), vowel("a"), spelling("a", "a")))
                .contains("source = \"a book\"");
        assertThat(render(refused, vowel("a"), spelling("a", "a")))
                .contains("source = \"Knowledge of volunteers on Werger\"");
    }

    @Test
    void the_alphabet_holds_the_lowercased_letters_of_every_rule() {
        assertThat(render(vowel("a"), spelling("Şa", "a"))).contains("alphabet = \"aş\"", "match = \"Şa\"");
    }
}
