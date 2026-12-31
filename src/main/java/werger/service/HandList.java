package werger.service;

import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/**
 * The words that {@code words.tsv}, the hand-written list beside a manifest, reads without a condition, each with its
 * reading. eDeng refuses a pack whose word file gives such a word again.
 */
record HandList(Map<String, String> says) {

    static final String NAME = "words.tsv";

    /** A word list without the words of the hand-written one, with a line for each word that is taken out. */
    record Split(WordList list, List<String> same, List<String> conflicts) {}

    static HandList of(Optional<String> file, WordRules rules) {
        return new HandList(file.stream()
                .flatMap(HandList::rows)
                .map(row -> row.split("\t", -1))
                .filter(HandList::unconditional)
                .collect(Collectors.toMap(
                        columns -> rules.key(columns[0]), columns -> plain(columns[1]), (first, _) -> first)));
    }

    /** The lines of the list after its header. */
    static Stream<String> rows(String text) {
        return text.lines().skip(1);
    }

    private static boolean unconditional(String[] columns) {
        return columns.length > 1 && (columns.length < 4 || columns[3].isBlank());
    }

    Split applied(WordList list, WordRules rules) {
        List<PackRow> taken = list.rows().stream()
                .filter(row -> row.entry() instanceof PackEntry.Spelling s && rules.takes(s) && lists(s, rules))
                .toList();
        Map<Boolean, List<PackEntry.Spelling>> bySameSounds =
                taken.stream().map(HandList::spelling).collect(Collectors.partitioningBy(s -> sameSounds(s, rules)));
        return new Split(
                without(list, Set.copyOf(taken)),
                bySameSounds.get(true).stream().map(HandList::line).distinct().toList(),
                bySameSounds.get(false).stream()
                        .map(s -> conflict(s, rules))
                        .distinct()
                        .toList());
    }

    private String conflict(PackEntry.Spelling spelling, WordRules rules) {
        return line(spelling) + ", `" + NAME + "` has " + Emails.masked(says.get(rules.key(spelling)));
    }

    private static WordList without(WordList list, Set<PackRow> taken) {
        List<PackRow> written =
                list.written().stream().filter(row -> !taken.contains(row)).toList();
        return new WordList(
                WordFile.render(
                        WordFile.spellings(written.stream().map(PackRow::entry).toList())),
                list.rows(),
                list.ruled().stream().filter(row -> !taken.contains(row)).toList(),
                written,
                list.leftOut().stream().filter(row -> !taken.contains(row)).toList(),
                list.waiting().stream()
                        .filter(id ->
                                taken.stream().noneMatch(row -> row.entry().id().equals(id)))
                        .toList());
    }

    private boolean lists(PackEntry.Spelling spelling, WordRules rules) {
        return says.containsKey(rules.key(spelling));
    }

    private boolean sameSounds(PackEntry.Spelling spelling, WordRules rules) {
        return says.get(rules.key(spelling)).equals(plain(said(spelling)));
    }

    private static PackEntry.Spelling spelling(PackRow row) {
        return (PackEntry.Spelling) row.entry();
    }

    private static String said(PackEntry.Spelling spelling) {
        return "/" + String.join("", spelling.exampleSaid()) + "/";
    }

    private static String line(PackEntry.Spelling spelling) {
        return Emails.masked(spelling.exampleWritten()) + " " + Emails.masked(said(spelling));
    }

    private static String plain(String say) {
        return Normalizer.normalize(say, Normalizer.Form.NFC).strip().replaceAll("\\s+", " ");
    }
}
