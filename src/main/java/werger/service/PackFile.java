package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;

/** A language pack as eDeng's {@code language.toml}. The same entries give the same bytes. */
public final class PackFile {
    static final String LICENCE = "CC0-1.0";

    private static final Comparator<PackEntry.Spelling> SUBMITTED =
            Comparator.comparing(PackEntry.Spelling::submittedAt).thenComparing(PackFile::rule);
    private static final String TEMPLATE = """
            schema = 1
            min_engine = %s
            language = %s
            inventory_version = %s
            licence = %s
            source = %s

            [inventory]
            vowels = %s
            consonants = %s

            [fold]
            alphabet = %s
            map = {}

            [[pass]]
            type = "letters"
            """;

    /**
     * The header values of a pack, each as a TOML literal. A new pack takes them from eDeng's template. An existing
     * pack keeps its own, except that its source also gains the contributors' sources.
     *
     * @param minEngine the oldest engine that reads the pack
     * @param inventoryVersion the version of the sound set
     * @param source where the sounds and rules come from
     */
    record Header(String minEngine, String inventoryVersion, String source) {
        static Header fresh(List<String> sources) {
            return new Header(quoted("0.2.0-alpha.1"), "1", PackSource.merged(Optional.empty(), sources));
        }

        /** Keeps every part of the current source. */
        Header withSource(List<String> sources) {
            return new Header(minEngine, inventoryVersion, PackSource.merged(Optional.of(source), sources));
        }
    }

    private PackFile() {}

    /**
     * Renders the pack of {@code entries}, whatever their status. An entry eDeng would refuse is left out, as is a
     * spelling that names a sound the entries do not hold. Empty when no spelling is left, because eDeng refuses a pack
     * without a rule.
     */
    public static Optional<String> render(Language language, List<EntryView> entries, List<String> sources) {
        List<PackEntry> drafts = entries.stream().map(EntryView::entry).toList();
        return hasRule(kept(drafts))
                ? Optional.of(render(language.code(), drafts, Header.fresh(sources)))
                : Optional.empty();
    }

    /**
     * The zero-based positions of the entries that no pack of {@code entries} keeps. A spelling that a later one with
     * the same letters supersedes is not among them.
     *
     * @param entries the entries of one language
     * @return the positions in ascending order
     */
    public static List<Integer> omitted(List<PackEntry> entries) {
        PackInventory inventory = PackInventory.of(entries);
        return IntStream.range(0, entries.size())
                .filter(at -> !keeps(inventory, entries.get(at)))
                .boxed()
                .toList();
    }

    static boolean hasRule(List<PackEntry> kept) {
        return !spellings(kept).isEmpty();
    }

    static String render(String code, List<PackEntry> entries, Header header) {
        PackInventory inventory = PackInventory.of(entries);
        List<PackEntry.Spelling> spellings = spellings(kept(entries));
        String head = TEMPLATE.formatted(
                header.minEngine(),
                quoted(code),
                header.inventoryVersion(),
                quoted(LICENCE),
                header.source(),
                array(inventory.vowels()),
                array(inventory.consonants()),
                quoted(alphabet(spellings)));
        return head + rules(spellings);
    }

    /**
     * The entries the pack of {@code entries} holds. Of spellings whose letters differ in case only, eDeng would use
     * one, so only the one submitted last is kept.
     */
    static List<PackEntry> kept(List<PackEntry> entries) {
        PackInventory inventory = PackInventory.of(entries);
        List<PackEntry> accepted =
                entries.stream().filter(entry -> keeps(inventory, entry)).toList();
        Set<PackEntry> latest = Set.copyOf(spellings(accepted).stream()
                .collect(Collectors.toMap(
                        spelling -> spelling.letters().toLowerCase(Locale.ROOT),
                        Function.identity(),
                        BinaryOperator.maxBy(SUBMITTED)))
                .values());
        return accepted.stream()
                .filter(entry -> entry instanceof PackEntry.Sound || latest.contains(entry))
                .toList();
    }

    static boolean keeps(PackInventory inventory, PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound ->
                inventory.vowels().contains(sound.symbol())
                        || inventory.consonants().contains(sound.symbol());
            case PackEntry.Spelling spelling ->
                inventory.accepts(spelling) && !rule(spelling).contains(PackSource.PLACEHOLDER);
        };
    }

    private static List<PackEntry.Spelling> spellings(List<PackEntry> entries) {
        return entries.stream()
                .flatMap(entry -> entry instanceof PackEntry.Spelling spelling ? Stream.of(spelling) : Stream.empty())
                .toList();
    }

    private static String rules(List<PackEntry.Spelling> spellings) {
        return spellings.stream()
                .map(PackFile::rule)
                .distinct()
                .sorted()
                .map(rule -> "\n" + rule)
                .collect(Collectors.joining());
    }

    static String rule(PackEntry.Spelling spelling) {
        return """
                [[pass.rule]]
                match = %s
                sounds = %s
                examples = [[%s, %s]]
                """.formatted(
                        quoted(spelling.letters()),
                        quoted(String.join("", spelling.sounds())),
                        quoted(spelling.exampleWritten()),
                        quoted(String.join("", spelling.exampleSaid())));
    }

    /** Every letter a rule matches, in lowercase as eDeng compares them: the loader drops a letter not listed. */
    private static String alphabet(List<PackEntry.Spelling> spellings) {
        return spellings.stream()
                .flatMapToInt(
                        spelling -> spelling.letters().toLowerCase(Locale.ROOT).codePoints())
                .distinct()
                .sorted()
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    private static String array(List<String> texts) {
        return texts.stream().map(PackFile::quoted).collect(Collectors.joining(", ", "[", "]"));
    }

    static String quoted(String text) {
        return text.codePoints().mapToObj(PackFile::escaped).collect(Collectors.joining("", "\"", "\""));
    }

    private static String escaped(int c) {
        return switch (c) {
            case '"' -> "\\\"";
            case '\\' -> "\\\\";
            case '\b' -> "\\b";
            case '\t' -> "\\t";
            case '\n' -> "\\n";
            case '\f' -> "\\f";
            case '\r' -> "\\r";
            default -> c < 0x20 || c == 0x7f ? "\\u%04X".formatted(c) : Character.toString(c);
        };
    }
}
