package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static werger.service.PackEntries.consonant;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import werger.adapters.db.PackEntryRepo;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

/** Whether a file a maintainer edited still holds an entry. */
class HandEditsTest {
    private static final PackEntry.Spelling SH = spelling("sh", List.of("ʃ"), "Sha", List.of("ʃ", "a"));

    private static final String EDITED = """
            # edited by hand
            [inventory]
            vowels = [
              'a', # the open one
            ]
            consonants = [ 'ʃ' ]

            [[pass]]
            type = 'letters'
            [[pass.rule]]
            match='zz'
            sounds = 'ʃ'
            [[pass.rule]]
              sounds = 'ʃ'   # order changed
              match = 'SH'
            """;

    private final PackTarget target = mock(PackTarget.class);
    private final PackEntryRepo entries = mock(PackEntryRepo.class);

    private Optional<Boolean> holds(PackEntry entry, String manifest, Optional<String> words) {
        return holds(entry, manifest, words, List.of());
    }

    private Optional<Boolean> holds(PackEntry entry, String manifest, Optional<String> words, List<PackRow> rows) {
        var file = new PackTarget.Snapshot(Optional.of(manifest), "main-sha", "crates/x/language.toml");
        when(target.current("zxx")).thenReturn(Result.ok(file));
        when(target.beside(file, WordFile.NAME))
                .thenReturn(Result.ok(new PackTarget.Snapshot(words, "main-sha", "crates/x/volunteers.tsv")));
        when(target.beside(file, HandList.NAME)).thenReturn(Result.ok(handList(Optional.empty())));
        when(entries.packRows("zxx")).thenReturn(rows);
        return new HandEdits(target, entries).holds(entry);
    }

    private static PackTarget.Snapshot handList(Optional<String> content) {
        return new PackTarget.Snapshot(content, "main-sha", "crates/x/words.tsv");
    }

    private Optional<Boolean> holdsBesideHandList(PackEntry entry, String list) {
        return holdsBesideHandList(entry, "[inventory]\n", Result.ok(handList(Optional.of(list))), List.of());
    }

    private Optional<Boolean> holdsBesideHandList(
            PackEntry entry, String manifest, Result<SourceError, PackTarget.Snapshot> list, List<PackRow> rows) {
        return holdsBeside(entry, manifest, Result.ok(handList(Optional.empty())), list, rows);
    }

    private Optional<Boolean> holdsBeside(
            PackEntry entry,
            String manifest,
            Result<SourceError, PackTarget.Snapshot> words,
            Result<SourceError, PackTarget.Snapshot> list,
            List<PackRow> rows) {
        var file = new PackTarget.Snapshot(Optional.of(manifest), "main-sha", "crates/x/language.toml");
        when(target.current("zxx")).thenReturn(Result.ok(file));
        when(target.beside(file, WordFile.NAME)).thenReturn(words);
        when(target.beside(file, HandList.NAME)).thenReturn(list);
        when(entries.packRows("zxx")).thenReturn(rows);
        return new HandEdits(target, entries).holds(entry);
    }

    @Test
    void the_hand_written_word_list_holds_its_word_with_the_same_reading() {
        assertThat(holdsBesideHandList(SH, "written\tsay\tnote\nSha\t/ʃ a/\t\n"))
                .contains(true);
        assertThat(holdsBesideHandList(SH, "written\tsay\tnote\nSha\t/ʃu/\t\n")).contains(false);
    }

    @Test
    void the_hand_written_word_list_holds_a_word_that_the_pack_folds_to_the_same_one() {
        PackEntry.Spelling word = spelling("m", List.of("m"), "m'a", List.of("m", "a"));
        String folding = "[inventory]\nvowels = ['a']\nconsonants = ['m']\n[fold.map]\n\"’\" = \"'\"\n";
        var list =
                Result.<SourceError, PackTarget.Snapshot>ok(handList(Optional.of("written\tsay\tnote\nm’a\t/ma/\t\n")));

        assertThat(holdsBesideHandList(word, folding, list, List.of())).contains(true);
        assertThat(holdsBesideHandList(word, "[inventory]\n", list, List.of())).contains(false);
    }

    @Test
    void a_row_with_a_condition_in_the_hand_written_word_list_holds_its_word() {
        assertThat(holdsBesideHandList(SH, "written\tsay\tnote\twhen\nSha\t/ʃu/\t\tprev=a\nSha\t/ʃa/\t\tnext=a\n"))
                .contains(true);
    }

    @Test
    void the_header_of_the_hand_written_word_list_is_no_word() {
        PackEntry.Spelling header = spelling("w", List.of("w"), "written", List.of("say"));

        assertThat(holdsBesideHandList(header, "written\tsay\tnote\n")).contains(false);
    }

    @Test
    void a_hand_written_word_list_that_is_missing_holds_nothing() {
        assertThat(holdsBesideHandList(SH, "[inventory]\n", Result.ok(handList(Optional.empty())), List.of()))
                .contains(false);
    }

    @Test
    void a_hand_written_word_list_that_cannot_be_read_gives_no_answer() {
        assertThat(holdsBesideHandList(SH, "[inventory]\n", Result.err(new SourceError.Rejected("no")), List.of()))
                .isEmpty();
        assertThat(holdsBesideHandList(SH, "written\tsay\tnote\nSha /ʃa/\n")).isEmpty();
    }

    @Test
    void a_hit_in_one_file_wins_over_another_file_that_cannot_be_read() {
        Result<SourceError, PackTarget.Snapshot> down = Result.err(new SourceError.Rejected("no"));
        var hit = Result.<SourceError, PackTarget.Snapshot>ok(handList(Optional.of("written\tsay\tnote\nSha\t/ʃa/\n")));

        assertThat(holdsBeside(SH, "[inventory]\n", down, hit, List.of())).contains(true);
        assertThat(holdsBeside(SH, "[inventory\n", Result.ok(handList(Optional.empty())), hit, List.of()))
                .contains(true);
        assertThat(holdsBeside(SH, EDITED, down, down, List.of())).contains(true);
    }

    @Test
    void a_change_that_keeps_the_example_is_not_held_by_the_row_in_the_hand_written_word_list() {
        PackEntry.Spelling change = spelling("x", List.of("ʃ"), "sha", List.of("ʃa"));
        var list =
                Result.<SourceError, PackTarget.Snapshot>ok(handList(Optional.of("written\tsay\tnote\nSha\t/ʃa/\n")));

        assertThat(holdsBesideHandList(change, "[inventory]\n", list, replacing(SH, true, change)))
                .contains(false);
        assertThat(holdsBesideHandList(change, "[inventory]\n", list, replacing(SH, false, change)))
                .contains(true);
    }

    @Test
    void a_change_of_a_capital_letter_in_the_example_is_held_by_the_row_that_has_the_new_word() {
        PackEntry.Spelling small = spelling("k", List.of("k"), "ka", List.of("k", "a"));
        PackEntry.Spelling change = spelling("k", List.of("k"), "Ka", List.of("k", "a"));
        List<PackRow> rows = replacing(small, true, change);
        var own = Result.<SourceError, PackTarget.Snapshot>ok(handList(Optional.of("written\tsay\tnote\nka\t/ka/\n")));
        var both = Result.<SourceError, PackTarget.Snapshot>ok(
                handList(Optional.of("written\tsay\tnote\nka\t/ka/\nKa\t/ka/\n")));

        assertThat(holdsBesideHandList(change, "[inventory]\n", own, rows)).contains(false);
        assertThat(holdsBesideHandList(change, "[inventory]\n", both, rows)).contains(true);
        assertThat(holds(change, "[inventory]\n", Optional.of("ka\t/ka/\n"), rows))
                .contains(false);
        assertThat(holds(change, "[inventory]\n", Optional.of("ka\t/ka/\nKa\t/ka/\n"), rows))
                .contains(true);
    }

    @Test
    void the_hand_written_word_list_is_read_beside_a_manifest_werger_wrote() {
        List<PackEntry> known = List.of(consonant("ʃ"), vowel("a"), SH);
        String written = PackFile.render("zxx", known, PackFile.Header.fresh(List.of("mine")));
        var rows = known.stream().map(HandEditsTest::approved).toList();
        var list = Result.<SourceError, PackTarget.Snapshot>ok(handList(Optional.of(WordFile.render(List.of(SH)))));

        assertThat(holdsBesideHandList(SH, written, list, rows)).contains(true);
    }

    @Test
    void a_sound_does_not_need_the_hand_written_word_list() {
        assertThat(holds(vowel("e"), EDITED, Optional.empty())).contains(false);

        verify(target, never()).beside(any(), eq(HandList.NAME));
    }

    @Test
    void a_hand_edited_manifest_holds_its_rules_and_sounds_however_they_are_written() {
        assertThat(holds(SH, EDITED, Optional.empty())).contains(true);
        assertThat(holds(vowel("a"), EDITED, Optional.empty())).contains(true);
    }

    @Test
    void an_entry_the_edited_manifest_no_longer_has_is_not_held() {
        assertThat(holds(spelling("ch", List.of("ʃ"), "Cha", List.of("ʃ")), EDITED, Optional.empty()))
                .contains(false);
        assertThat(holds(vowel("e"), EDITED, Optional.empty())).contains(false);
    }

    @Test
    void a_hand_edited_word_file_holds_its_rows() {
        Optional<String> words = Optional.of("written\tsay\tnote\n# mine\n Sha \t/ʃ a/\tseen\n");

        assertThat(holds(SH, "[inventory]\n", words)).contains(true);
        assertThat(holds(spelling("ch", List.of("ʃ"), "Cha", List.of("ʃ")), "[inventory]\n", words))
                .contains(false);
    }

    @Test
    void text_that_cannot_be_read_gives_no_answer() {
        assertThat(holds(SH, "[inventory\n", Optional.empty())).isEmpty();
        assertThat(holds(SH, "[inventory]\n", Optional.of("Sha /ʃa/\n"))).isEmpty();
    }

    @Test
    void a_line_without_a_tab_that_cannot_be_this_entry_is_skipped() {
        assertThat(holds(SH, "[inventory]\n", Optional.of("Cha /ʃa/\n"))).contains(false);
        assertThat(holds(SH, "[inventory]\n", Optional.of("Cha /ʃa/\nSha\t/ʃa/\n")))
                .contains(true);
    }

    @Test
    void a_row_added_by_hand_beside_a_manifest_werger_wrote_is_held() {
        List<PackEntry> known = List.of(consonant("ʃ"), vowel("a"), SH);
        String manifest = PackFile.render("zxx", known, PackFile.Header.fresh(List.of("mine")));
        var rows = known.stream().map(HandEditsTest::approved).toList();

        assertThat(holds(SH, manifest, Optional.of("written\tsay\tnote\nSha\t/ʃa/\tmine\n"), rows))
                .contains(true);
    }

    @Test
    void a_change_of_the_example_only_is_not_held_by_the_rule_of_the_entry_it_replaces() {
        PackEntry.Spelling change = spelling("sh", List.of("ʃ"), "Shu", List.of("ʃ", "u"));
        PackEntry.Sound oldSound = vowel("a");
        PackEntry.Sound newSound = vowel("a");

        assertThat(holds(change, EDITED, Optional.empty(), replacing(SH, true, change)))
                .contains(false);
        assertThat(holds(newSound, EDITED, Optional.empty(), replacing(oldSound, true, newSound)))
                .contains(false);
    }

    @Test
    void a_change_of_the_example_is_held_while_the_word_file_has_its_row() {
        PackEntry.Spelling change = spelling("sh", List.of("ʃ"), "Shu", List.of("ʃ", "u"));

        assertThat(holds(change, EDITED, Optional.of("Shu\t/ʃu/\n"), replacing(SH, true, change)))
                .contains(true);
    }

    @Test
    void a_change_of_the_letters_is_not_held_by_the_row_that_the_landed_entry_had() {
        PackEntry.Spelling change = spelling("x", List.of("ʃ"), "sha", List.of("ʃa"));
        Optional<String> row = Optional.of("Sha\t/ʃa/\n");

        assertThat(holds(change, EDITED, row, replacing(SH, true, change))).contains(false);
        assertThat(holds(change, EDITED, row, replacing(SH, false, change))).contains(true);
        assertThat(holds(change, EDITED.replace("'SH'", "'x'"), row, replacing(SH, true, change)))
                .contains(true);
    }

    @Test
    void a_change_of_the_example_is_held_while_the_manifest_has_its_example() {
        PackEntry.Spelling change = spelling("sh", List.of("ʃ"), "Ash", List.of("a", "ʃ"));
        List<PackRow> rows = replacing(SH, true, change);

        assertThat(holds(change, EDITED + "examples = [['Ash', '/a ʃ/']]\n", Optional.empty(), rows))
                .contains(true);
        assertThat(holds(change, EDITED + "examples = [['Sha', 'ʃa']]\n", Optional.empty(), rows))
                .contains(false);
    }

    @Test
    void a_change_that_keeps_the_rule_and_the_example_is_not_held_by_the_manifest() {
        PackEntry.Spelling change = spelling("SH", List.of("ʃ"), "Sha", List.of("ʃa"));

        assertThat(holds(
                        change, EDITED + "examples = [['Sha', 'ʃa']]\n", Optional.empty(), replacing(SH, true, change)))
                .contains(false);
    }

    @Test
    void a_change_is_held_by_a_hand_written_rule_that_is_not_that_of_a_landed_entry_it_replaces() {
        PackEntry.Spelling change = spelling("sh", List.of("ʃ"), "Shu", List.of("ʃ", "u"));
        PackEntry.Spelling otherRule = spelling("ch", List.of("ʃ"), "Cha", List.of("ʃ"));

        assertThat(holds(change, EDITED, Optional.empty(), replacing(otherRule, true, change)))
                .contains(true);
        assertThat(holds(change, EDITED, Optional.empty(), replacing(SH, false, change)))
                .contains(true);
    }

    private static List<PackRow> replacing(PackEntry old, boolean landed, PackEntry change) {
        return List.of(
                new PackRow(
                        old,
                        new ReviewState(PackEntryStatus.SUPERSEDED, Optional.empty(), 1, landed),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.of(PackEntryStatus.LANDED)),
                new PackRow(
                        change,
                        new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false),
                        Optional.of(old.id()),
                        Optional.of(old.id()),
                        Optional.empty()));
    }

    @Test
    void a_manifest_werger_wrote_is_left_to_the_settlement() {
        List<PackEntry> known = List.of(consonant("ʃ"), vowel("a"), SH);
        String written = PackFile.render("zxx", known, PackFile.Header.fresh(List.of("mine")));
        var rows = known.stream().map(HandEditsTest::approved).toList();

        assertThat(holds(SH, written, Optional.empty(), rows)).contains(false);
    }

    @Test
    void a_word_file_beside_a_manifest_werger_wrote_is_read_also_when_werger_wrote_it() {
        List<PackEntry> known = List.of(consonant("ʃ"), vowel("a"), SH);
        String written = PackFile.render("zxx", known, PackFile.Header.fresh(List.of("mine")));
        var rows = known.stream().map(HandEditsTest::approved).toList();

        assertThat(holds(SH, written, Optional.of(WordFile.render(List.of(SH))), rows))
                .contains(true);
    }

    @Test
    void a_word_file_werger_wrote_is_left_to_the_settlement_only_beside_a_manifest_that_names_its_sounds() {
        Optional<String> words = Optional.of(WordFile.render(List.of(SH)));
        var rows = List.of(approved(SH));

        assertThat(holds(SH, WordSettlementTest.MANIFEST, words, rows)).contains(false);
        assertThat(holds(SH, "schema = 1\n", words, rows)).contains(true);
    }

    @Test
    void stored_entries_that_cannot_be_read_give_no_answer() {
        var file = new PackTarget.Snapshot(Optional.of(EDITED), "main-sha", "crates/x/language.toml");
        when(target.current("zxx")).thenReturn(Result.ok(file));
        when(entries.packRows("zxx")).thenThrow(new DataAccessResourceFailureException("down"));

        assertThat(new HandEdits(target, entries).holds(SH)).isEmpty();
    }

    private static PackRow approved(PackEntry entry) {
        return new PackRow(
                entry,
                new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    @Test
    void a_file_that_cannot_be_fetched_gives_no_answer() {
        when(target.current("zxx")).thenReturn(Result.err(new SourceError.Rejected("no")));

        assertThat(new HandEdits(target, entries).holds(SH)).isEmpty();
    }
}
