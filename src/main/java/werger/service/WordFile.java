package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.HandRule;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/**
 * {@code volunteers.tsv}, the word list Werger writes beside a manifest with hand-written parts. A row holds a
 * spelling's example and its reading; the letter rule of the spelling and every sound stay out.
 */
final class WordFile {
    static final String NAME = "volunteers.tsv";
    static final String HEADER = "written\tsay\tnote\n";

    private WordFile() {}

    static String row(PackEntry.Spelling spelling) {
        return spelling.exampleWritten() + "\t/" + String.join("", spelling.exampleSaid()) + "/\t";
    }

    /** The header and one row for each distinct word, sorted. */
    static String render(List<PackEntry.Spelling> spellings) {
        return HEADER
                + spellings.stream()
                        .map(WordFile::row)
                        .distinct()
                        .sorted()
                        .map(row -> row + "\n")
                        .collect(Collectors.joining());
    }

    static List<PackEntry.Spelling> spellings(List<PackEntry> entries) {
        return entries.stream()
                .flatMap(entry -> entry instanceof PackEntry.Spelling spelling ? Stream.of(spelling) : Stream.empty())
                .toList();
    }

    /** True when {@code file} is what Werger renders from the entries of {@code known} it names. */
    static boolean wrote(String file, List<PackEntry> known) {
        return render(spellings(known).stream()
                        .filter(spelling -> names(file, spelling))
                        .toList())
                .equals(file);
    }

    private static boolean names(String file, PackEntry.Spelling spelling) {
        return file.contains("\n" + row(spelling) + "\n");
    }

    /**
     * How the entries are settled against a word file. Entries of one word share a key, so only one of them is landed
     * even where their rows are the same. A confirmed entry takes the row before the one that holds it, so a change
     * whose row did not change still lands. A landed entry stays landed while its change is open, so that rejecting or
     * withdrawing the change can give it back. A sound is held while the manifest lists it.
     */
    static PackSettlement.Holding holding(String file, WordRules rules) {
        Comparator<PackRow> confirmedThenLanded = Comparator.<PackRow, Boolean>comparing(
                        row -> PackRows.confirmed(row.state().status()))
                .thenComparing(row -> row.state().landed());
        return new PackSettlement.Holding(
                entry -> switch (entry) {
                    case PackEntry.Sound sound -> listed(sound, rules.inventory());
                    case PackEntry.Spelling spelling -> names(file, spelling);
                },
                entry -> key(entry, rules),
                confirmedThenLanded.thenComparing(PackSettlement.PREFERENCE),
                entry -> entry instanceof PackEntry.Spelling);
    }

    private static boolean listed(PackEntry.Sound sound, PackInventory inventory) {
        return HandRules.sounds(inventory).contains(HandRule.of(sound));
    }

    static PackRows.Key key(PackEntry entry, WordRules rules) {
        return switch (entry) {
            case PackEntry.Sound sound -> PackRows.Key.of(sound);
            case PackEntry.Spelling spelling -> new PackRows.Key(false, rules.key(spelling));
        };
    }
}
