package werger.service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;

/** A language pack as eDeng's {@code language.toml}. The same entries give the same bytes. */
public final class PackFile {
    static final String LICENCE = "CC0-1.0";

    private static final String FALLBACK_SOURCE = "Knowledge of volunteers on Werger";
    // eDeng's audit refuses a source that starts as a placeholder, and any file that holds the second form.
    private static final Pattern BEFORE_FIRST_WORD = Pattern.compile("^[^\\p{IsAlphabetic}\\p{N}]+");
    private static final Pattern PLACEHOLDER_START =
            Pattern.compile("^(REPLACE|(?i:replace)(?![\\p{IsAlphabetic}\\p{N}]))");
    private static final String PLACEHOLDER = "REPLACE:";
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
     * The values a new pack takes from eDeng's template and an existing one keeps, each as a TOML literal.
     *
     * @param minEngine the oldest engine that reads the pack
     * @param inventoryVersion the version of the sound set
     * @param source where the sounds and rules come from
     */
    record Header(String minEngine, String inventoryVersion, String source) {
        static Header fresh(List<String> sources) {
            return new Header(quoted("0.2.0-alpha.1"), "1", sourceOf(sources));
        }

        Header withSource(List<String> sources) {
            return new Header(minEngine, inventoryVersion, sourceOf(sources));
        }
    }

    private PackFile() {}

    /**
     * Renders the pack of {@code entries}, whatever their status. An entry eDeng would refuse is left out, as is a
     * spelling that names a sound the entries do not hold.
     */
    public static String render(Language language, List<EntryView> entries, List<String> sources) {
        List<PackEntry> drafts = entries.stream().map(EntryView::entry).toList();
        return render(language.code(), drafts, Header.fresh(sources));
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

    /** The entries the pack of {@code entries} holds. */
    static List<PackEntry> kept(List<PackEntry> entries) {
        PackInventory inventory = PackInventory.of(entries);
        return entries.stream().filter(entry -> keeps(inventory, entry)).toList();
    }

    private static boolean keeps(PackInventory inventory, PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound ->
                inventory.vowels().contains(sound.symbol())
                        || inventory.consonants().contains(sound.symbol());
            case PackEntry.Spelling spelling ->
                inventory.accepts(spelling) && !rule(spelling).contains(PLACEHOLDER);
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

    /** Every letter a rule matches: the loader drops a letter that is not listed. */
    private static String alphabet(List<PackEntry.Spelling> spellings) {
        return spellings.stream()
                .flatMapToInt(
                        spelling -> spelling.letters().toLowerCase(Locale.ROOT).codePoints())
                .distinct()
                .sorted()
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
    }

    private static String sourceOf(List<String> sources) {
        String joined = sources.stream()
                .map(String::strip)
                .filter(PackFile::namesASource)
                .distinct()
                .sorted()
                .collect(Collectors.joining("; "));
        return quoted(joined.isEmpty() ? FALLBACK_SOURCE : joined);
    }

    private static boolean namesASource(String source) {
        String words = BEFORE_FIRST_WORD.matcher(source).replaceFirst("");
        return !words.isEmpty() && !PLACEHOLDER_START.matcher(words).find() && !source.contains(PLACEHOLDER);
    }

    private static String array(List<String> texts) {
        return texts.stream().map(PackFile::quoted).collect(Collectors.joining(", ", "[", "]"));
    }

    /** {@code text} as a TOML basic string. */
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
