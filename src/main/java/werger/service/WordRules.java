package werger.service;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.toml.TomlMapper;
import werger.domain.HandRule;
import werger.domain.PackEntry;
import werger.domain.SoundClass;

/**
 * What eDeng's word list loader accepts in a pack, and which words it takes for one. The rules repeat
 * {@code crates/edeng/src/lexicon.rs} and {@code fold.rs} in eDeng, which refuses a whole pack for one row that breaks
 * them. They come from the pack's manifest, which Werger reads and never writes.
 */
record WordRules(
        PackInventory inventory,
        Optional<String> alphabet,
        Map<Integer, String> folds,
        String joiners,
        Set<HandRule> letterRules) {
    private static final int MAX_WRITTEN = 64;
    private static final int MAX_SAY = 128;
    private static final Logger LOG = LoggerFactory.getLogger(WordRules.class);

    /** Empty when the manifest is not TOML or does not list its sounds. */
    static Optional<WordRules> of(String manifest) {
        try {
            return rules(new TomlMapper().readTree(manifest));
        } catch (JacksonException e) {
            // The message quotes the file, so only the type is logged.
            LOG.warn("a pack manifest does not parse: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static Optional<WordRules> rules(JsonNode manifest) {
        Optional<List<String>> vowels = strings(manifest.path("inventory").path("vowels"));
        Optional<List<String>> consonants = strings(manifest.path("inventory").path("consonants"));
        JsonNode fold = manifest.path("fold");
        Optional<String> alphabet = string(fold.path("alphabet")).map(WordRules::lower);
        Map<Integer, String> folds = folds(fold.path("map"));
        String joiners = string(manifest.path("tokens").path("joiners")).orElse("");
        Set<HandRule> rules = letterRules(manifest);
        return vowels.flatMap(
                v -> consonants.map(c -> new WordRules(new PackInventory(v, c), alphabet, folds, joiners, rules)));
    }

    private static Map<Integer, String> folds(JsonNode map) {
        return map.properties().stream()
                .filter(entry -> !entry.getKey().isEmpty())
                .collect(Collectors.toMap(
                        entry -> lower(entry.getKey()).codePointAt(0),
                        entry -> lower(string(entry.getValue()).orElse("")),
                        (_, later) -> later));
    }

    private static Optional<String> string(JsonNode node) {
        return node.isString() ? Optional.of(node.stringValue()) : Optional.empty();
    }

    private static Optional<List<String>> strings(JsonNode node) {
        return node.isArray()
                ? Optional.of(node.valueStream()
                        .flatMap(item -> string(item).stream())
                        .toList())
                : Optional.empty();
    }

    /** Whether the loader accepts the entry's row, and the row may be published. */
    boolean takes(PackEntry.Spelling spelling) {
        String written = spelling.exampleWritten();
        String said = String.join("", spelling.exampleSaid());
        return Stream.of(written, said).noneMatch(text -> Emails.in(text) || text.contains(PackSource.PLACEHOLDER))
                && written.codePointCount(0, written.length()) <= MAX_WRITTEN
                && isWord(nfc(written))
                && isReading(said);
    }

    private boolean isReading(String said) {
        // The two slashes count towards the limit.
        boolean fits = said.codePointCount(0, said.length()) + 2 <= MAX_SAY
                && said.codePoints().noneMatch(Character::isISOControl);
        List<String> groups = groups(said);
        return fits && !groups.isEmpty() && groups.stream().allMatch(inventory::splits);
    }

    /** The runs of a reading without whitespace. */
    static List<String> groups(String said) {
        return Stream.of(said.split("\\p{IsWhite_Space}+"))
                .filter(group -> !group.isEmpty())
                .toList();
    }

    private boolean isWord(String text) {
        int[] letters = text.codePoints().toArray();
        return letters.length > 0
                && IntStream.range(0, letters.length).allMatch(at -> belongs(letters, at))
                && text.codePoints().noneMatch(c -> fold(Character.toString(c)).isEmpty());
    }

    /** A letter, or after a letter or its marks: a mark, or a joiner before the next letter. */
    private boolean belongs(int[] letters, int at) {
        int c = letters[at];
        boolean afterLetter = at > 0 && (isLetter(letters[at - 1]) || isMark(letters[at - 1]));
        boolean joins = joiners.indexOf(c) >= 0 && at + 1 < letters.length && isLetter(letters[at + 1]);
        return isLetter(c) || afterLetter && (isMark(c) || joins);
    }

    /**
     * What two rows of one word share. A capitalized word is compared by its spelling, any other by what the pack folds
     * it to.
     */
    String key(PackEntry.Spelling spelling) {
        return key(spelling.exampleWritten());
    }

    /** Whether the manifest has this sound, or this letter rule without a context. */
    boolean holds(HandRule rule) {
        HandRule compared = comparable(rule);
        return switch (compared) {
            case HandRule.Phoneme _ -> HandRules.sounds(inventory).contains(compared);
            case HandRule.Letters _ -> letterRules.contains(compared);
        };
    }

    /** The form in which two rules are equal when eDeng reads them as one: any case, the sounds joined, in NFC. */
    static HandRule comparable(HandRule rule) {
        return switch (rule) {
            case HandRule.Phoneme(String symbol, SoundClass soundClass) ->
                new HandRule.Phoneme(nfc(symbol), soundClass);
            case HandRule.Letters(String letters, List<String> sounds) -> letterRule(letters, String.join("", sounds));
        };
    }

    private static HandRule letterRule(String letters, String sounds) {
        return new HandRule.Letters(lower(letters), List.of(nfc(sounds)));
    }

    private static Set<HandRule> letterRules(JsonNode manifest) {
        return manifest.path("pass")
                .valueStream()
                .filter(pass -> string(pass.path("type")).equals(Optional.of("letters")))
                .flatMap(pass -> pass.path("rule").valueStream())
                .filter(rule -> !rule.has("left") && !rule.has("right") && !rule.has("scope"))
                .map(rule -> letterRule(
                        string(rule.path("match")).orElse(""),
                        string(rule.path("sounds")).orElse("")))
                .collect(Collectors.toSet());
    }

    String key(String written) {
        return written.codePoints().anyMatch(Character::isUpperCase)
                ? "exact:" + exact(written)
                : "folded:" + fold(written);
    }

    private String exact(String written) {
        return nfc(written)
                .codePoints()
                .mapToObj(c -> {
                    String own = Character.toString(c);
                    String folded = fold(own);
                    return Character.isAlphabetic(c) || isMark(c) || folded.isEmpty() ? own : folded;
                })
                .collect(Collectors.joining());
    }

    private String fold(String text) {
        return lower(text).codePoints().mapToObj(this::folded).collect(Collectors.joining());
    }

    private String folded(int c) {
        String own = Character.toString(c);
        boolean kept = c == '\''
                || alphabet.map(letters -> letters.indexOf(c) >= 0)
                        .orElseGet(() -> Character.isAlphabetic(c) || isMark(c));
        return folds.getOrDefault(c, kept ? own : asciiBase(own));
    }

    private static String asciiBase(String text) {
        int base = Normalizer.normalize(text, Normalizer.Form.NFD).codePointAt(0);
        return base >= 'a' && base <= 'z' ? Character.toString(base) : "";
    }

    // One code point at a time, as the loader does: lowercasing a whole text treats a final sigma differently.
    private static String lower(String text) {
        return nfc(text.codePoints()
                .mapToObj(c -> Character.toString(c).toLowerCase(Locale.ROOT))
                .collect(Collectors.joining()));
    }

    private static String nfc(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }

    private static boolean isLetter(int c) {
        return Character.isAlphabetic(c) && !isMark(c);
    }

    private static boolean isMark(int c) {
        return IntStream.of(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK)
                .anyMatch(type -> Character.getType(c) == type);
    }
}
