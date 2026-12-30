package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/**
 * The word file a language's entries give. {@code rows} are the entries in the pack, sounds included, which the file
 * cannot hold.
 */
record WordList(String content, List<PackRow> rows, List<PackRow> leftOut, List<UUID> waiting) {
    static WordList of(List<PackRow> stored, WordRules rules) {
        List<PackRow> rows = PackRows.inWords(
                stored,
                entry -> entry instanceof PackEntry.Spelling spelling && rules.takes(spelling),
                entry -> WordFile.key(entry, rules));
        List<PackEntry.Spelling> spellings =
                WordFile.spellings(rows.stream().map(PackRow::entry).toList());
        String content = WordFile.render(lastOfEachWord(spellings, rules));
        return of(content, rows);
    }

    private static WordList of(String content, List<PackRow> rows) {
        Set<String> written = content.lines().collect(Collectors.toSet());
        List<PackRow> words = rows.stream()
                .filter(row -> row.entry() instanceof PackEntry.Spelling)
                .toList();
        List<PackRow> leftOut =
                words.stream().filter(row -> !holds(written, row)).toList();
        List<UUID> waiting = words.stream()
                .filter(row -> holds(written, row) && !row.state().landed())
                .map(row -> row.entry().id())
                .toList();
        return new WordList(content, rows, leftOut, waiting);
    }

    private static boolean holds(Set<String> written, PackRow row) {
        return row.entry() instanceof PackEntry.Spelling spelling && written.contains(WordFile.row(spelling));
    }

    /** Of the readings of one word, the one submitted last. */
    private static List<PackEntry.Spelling> lastOfEachWord(List<PackEntry.Spelling> spellings, WordRules rules) {
        Comparator<PackEntry.Spelling> submitted = Comparator.comparing(PackEntry.Spelling::submittedAt);
        return List.copyOf(spellings.stream()
                .filter(rules::takes)
                .collect(Collectors.toMap(
                        rules::key,
                        spelling -> spelling,
                        BinaryOperator.maxBy(submitted.thenComparing(PackEntry.Spelling::id))))
                .values());
    }
}
