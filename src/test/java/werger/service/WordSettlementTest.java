package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;

/** Settling against a word file, whose rows hold neither the letters nor the sounds of an entry. */
class WordSettlementTest {
    static final String MANIFEST = """
            # written by hand
            [inventory]
            vowels = ["a", "e"]
            consonants = ["k", "t"]
            """;

    private static final WordRules RULES = WordRules.of(MANIFEST).orElseThrow();

    private static PackEntry.Spelling word(String letters, String written, String... sounds) {
        return spelling(letters, List.of(sounds), written, List.of(sounds));
    }

    private static PackEntry.Spelling respelled(String letters, PackEntry.Spelling old, String... sounds) {
        return spelling(letters, List.of(sounds), old.exampleWritten(), old.exampleSaid());
    }

    private static PackRow row(PackEntry entry, PackEntryStatus status, boolean landed) {
        return row(entry, status, landed, 1);
    }

    private static PackRow row(PackEntry entry, PackEntryStatus status, boolean landed, int round) {
        Optional<PackEntryStatus> from =
                status == PackEntryStatus.SUPERSEDED ? Optional.of(PackEntryStatus.LANDED) : Optional.empty();
        return new PackRow(
                entry,
                new ReviewState(status, Optional.empty(), round, landed),
                Optional.empty(),
                Optional.empty(),
                from);
    }

    private static PackRow replacing(PackRow old, PackRow row) {
        Optional<UUID> id = Optional.of(old.entry().id());
        return new PackRow(row.entry(), row.state(), id, id, row.supersededFrom());
    }

    private static String fileOf(PackEntry.Spelling... spellings) {
        return WordFile.render(Stream.of(spellings).toList());
    }

    /** The rows after one run over {@code file}. */
    private static List<PackRow> run(List<PackRow> rows, String file) {
        List<PackRow> changes = PackSettlement.settled(rows, rows, WordFile.holding(file, RULES))
                .changes();
        return rows.stream()
                .map(row -> changes.stream()
                        .filter(changed ->
                                changed.entry().id().equals(row.entry().id()))
                        .findFirst()
                        .orElse(row))
                .toList();
    }

    private static List<Boolean> landed(List<PackRow> rows) {
        return rows.stream().map(row -> row.state().landed()).toList();
    }

    private static void assertChangeReplaces(PackEntry.Spelling old, PackEntry.Spelling change) {
        PackRow replaced = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow confirmed = replacing(replaced, row(change, PackEntryStatus.APPROVED, false));
        String file = fileOf(old);

        List<PackRow> first = run(List.of(replaced, confirmed), file);

        assertThat(landed(first)).containsExactly(false, true);
        assertThat(first.getFirst().state().status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(first.getLast().state().status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(run(first, file)).isEqualTo(first);
    }

    @Test
    void a_landed_entry_whose_row_another_entry_took_is_no_longer_in_the_pack() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackRow replaced = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow waiting = replacing(replaced, row(word("kk", "ka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false));
        PackEntry.Spelling other = word("k", "ka", "k");
        PackRow taking = row(other, PackEntryStatus.APPROVED, false);

        List<PackRow> settled = run(List.of(replaced, waiting, taking), fileOf(other));

        assertThat(landed(settled)).containsExactly(false, false, true);
        assertThat(run(settled, fileOf(other))).isEqualTo(settled);
    }

    @Test
    void a_confirmed_entry_takes_the_row_of_a_rejected_one_that_has_an_open_change() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackRow rejected = new PackRow(
                old,
                new ReviewState(PackEntryStatus.SUPERSEDED, Optional.empty(), 2, true),
                Optional.empty(),
                Optional.empty(),
                Optional.of(PackEntryStatus.REJECTED));
        PackRow waiting = replacing(rejected, row(word("kk", "ka", "k"), PackEntryStatus.PENDING_REVIEW, false));
        PackRow second = row(word("k", "ka", "k", "a"), PackEntryStatus.APPROVED, false);

        List<PackRow> settled = run(List.of(rejected, waiting, second), fileOf(old));

        assertThat(landed(settled)).containsExactly(false, false, true);
    }

    @Test
    void confirmed_changes_of_two_entries_with_one_row_both_go_in_when_their_words_differ() {
        PackEntry.Spelling shared = word("k", "ka", "k", "a");
        PackRow first = row(shared, PackEntryStatus.SUPERSEDED, true);
        PackRow second = row(word("a", "ka", "k", "a"), PackEntryStatus.SUPERSEDED, false);
        PackRow ofFirst = replacing(first, row(word("k", "ke", "k", "e"), PackEntryStatus.APPROVED, false));
        PackRow ofSecond = replacing(second, row(word("t", "ta", "t", "a"), PackEntryStatus.APPROVED, false));

        List<PackRow> settled = run(List.of(first, second, ofFirst, ofSecond), fileOf(shared));

        assertThat(WordList.of(settled, RULES).content()).contains("ke\t/ke/", "ta\t/ta/");
    }

    @Test
    void a_landed_sound_stays_while_the_manifest_lists_it() {
        PackRow listed = row(vowel("a"), PackEntryStatus.LANDED, true);
        PackRow gone = row(vowel("o"), PackEntryStatus.LANDED, true);

        List<PackRow> settled = run(List.of(listed, gone), fileOf());

        assertThat(landed(settled)).containsExactly(true, false);
    }

    @Test
    void a_confirmed_sound_that_a_maintainer_listed_by_hand_becomes_landed() {
        PackRow added = row(vowel("e"), PackEntryStatus.APPROVED, false);
        PackRow unconfirmed = row(vowel("a"), PackEntryStatus.PENDING_REVIEW, false);

        List<PackRow> settled = run(List.of(added, unconfirmed), fileOf());

        assertThat(landed(settled)).containsExactly(true, false);
        assertThat(run(settled, fileOf())).isEqualTo(settled);
    }

    @Test
    void a_landed_sound_stays_when_the_manifest_writes_its_symbol_decomposed() {
        WordRules decomposed =
                WordRules.of(MANIFEST.replace("\"e\"", "\"e\u0302\"")).orElseThrow();
        PackRow sound = row(vowel("\u00ea"), PackEntryStatus.LANDED, true);

        assertThat(PackSettlement.settled(List.of(sound), List.of(sound), WordFile.holding(fileOf(), decomposed))
                        .changes())
                .isEmpty();
    }

    @Test
    void a_change_of_the_letters_only_takes_over_from_the_landed_entry() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");

        assertChangeReplaces(old, respelled("kk", old, "k", "a"));
    }

    @Test
    void a_change_of_the_sounds_only_takes_over_from_the_landed_entry() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");

        assertChangeReplaces(old, respelled("k", old, "k"));
    }

    @Test
    void of_two_unrelated_spellings_with_one_row_one_lands_and_stays_landed() {
        PackEntry.Spelling first = word("k", "ka", "k", "a");
        List<PackRow> rows = List.of(
                row(first, PackEntryStatus.APPROVED, false),
                row(respelled("a", first, "a"), PackEntryStatus.APPROVED, false));

        List<PackRow> settled = run(rows, fileOf(first));

        assertThat(landed(settled)).containsExactlyInAnyOrder(true, false);
        assertThat(run(settled, fileOf(first))).isEqualTo(settled);
    }

    @Test
    void a_waiting_change_with_the_same_row_does_not_displace_the_confirmed_entry() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackRow replaced = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow waiting =
                replacing(replaced, row(respelled("kk", old, "k", "a"), PackEntryStatus.PENDING_REVIEW, false, 2));

        List<PackRow> settled = run(List.of(replaced, waiting), fileOf(old));

        assertThat(landed(settled)).containsExactly(true, false);
        assertThat(run(settled, fileOf(old))).isEqualTo(settled);
    }

    private static List<PackRow> twoRuns(List<PackRow> rows, String file) {
        return run(run(rows, file), file);
    }

    private static List<Optional<UUID>> replaces(List<PackRow> rows) {
        return rows.stream().map(PackRow::replaces).toList();
    }

    @Test
    void an_unlanded_entry_with_the_same_row_leaves_a_landed_entry_with_an_open_change() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackRow replaced = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow change = replacing(replaced, row(word("kk", "kka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false));
        PackRow other = row(respelled("a", old, "k", "a"), PackEntryStatus.APPROVED, false);
        List<PackRow> rows = List.of(replaced, change, other);

        List<PackRow> settled = twoRuns(rows, fileOf(old));

        assertThat(settled).isEqualTo(rows);
    }

    @Test
    void a_landed_entry_with_an_open_change_stays_while_the_file_lacks_its_row() {
        PackRow replaced = row(word("k", "ka", "k", "a"), PackEntryStatus.SUPERSEDED, true);
        PackRow change = replacing(replaced, row(word("kk", "kka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false));
        List<PackRow> rows = List.of(replaced, change);

        assertThat(twoRuns(rows, fileOf())).isEqualTo(rows);
    }

    @Test
    void a_confirmed_change_takes_the_entry_out_once_the_file_holds_it() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackEntry.Spelling confirmed = word("kk", "kka", "k", "a");
        PackRow replaced = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow change = replacing(replaced, row(confirmed, PackEntryStatus.APPROVED, false));
        PackRow other = row(respelled("a", old, "k", "a"), PackEntryStatus.APPROVED, false);
        List<PackRow> rows = List.of(replaced, change, other);

        List<PackRow> waiting = twoRuns(rows, fileOf(old));

        assertThat(waiting).isEqualTo(rows);
        assertThat(landed(twoRuns(waiting, fileOf(old, confirmed)))).containsExactly(false, true, true);
    }

    @Test
    void two_landed_entries_with_one_row_and_open_changes_both_stay() {
        PackEntry.Spelling old = word("k", "ka", "k", "a");
        PackRow one = row(old, PackEntryStatus.SUPERSEDED, true);
        PackRow two = row(respelled("a", old, "k", "a"), PackEntryStatus.SUPERSEDED, true);
        List<PackRow> rows = List.of(
                one,
                two,
                replacing(one, row(word("kk", "kka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false)),
                replacing(two, row(word("aa", "aka", "k", "a"), PackEntryStatus.PENDING_REVIEW, false)));

        List<PackRow> settled = twoRuns(rows, fileOf(old));

        assertThat(landed(settled)).containsExactly(true, true, false, false);
        assertThat(replaces(settled)).isEqualTo(replaces(rows));
    }

    @Test
    void a_landed_sound_is_no_longer_landed_and_stays_confirmed() {
        List<PackRow> rows = List.of(row(vowel("o"), PackEntryStatus.LANDED, true));

        List<PackRow> settled = run(rows, fileOf(word("k", "ka", "k", "a")));

        assertThat(settled.getFirst().state().landed()).isFalse();
        assertThat(settled.getFirst().state().status()).isEqualTo(PackEntryStatus.APPROVED);
        assertThat(run(settled, fileOf())).isEqualTo(settled);
    }

    @Test
    void words_of_one_letter_rule_both_land() {
        PackEntry.Spelling ka = word("k", "ka", "k", "a");
        PackEntry.Spelling ke = word("k", "ke", "k", "e");
        List<PackRow> rows =
                List.of(row(ka, PackEntryStatus.APPROVED, false), row(ke, PackEntryStatus.APPROVED, false));

        assertThat(landed(run(rows, fileOf(ka, ke)))).containsExactly(true, true);
    }

    @Test
    void two_replaced_entries_of_one_letter_rule_are_not_both_made_live() {
        PackEntry.Spelling ka = word("k", "ka", "k", "a");
        PackEntry.Spelling ke = word("k", "ke", "k", "e");
        List<PackRow> rows =
                List.of(row(ka, PackEntryStatus.SUPERSEDED, true), row(ke, PackEntryStatus.SUPERSEDED, true));

        List<PackRow> settled = run(rows, fileOf(ka, ke));

        assertThat(settled)
                .filteredOn(row -> row.state().status() == PackEntryStatus.LANDED)
                .hasSize(1);
        assertThat(run(settled, fileOf(ka, ke))).isEqualTo(settled);
    }
}
