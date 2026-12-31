package werger.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.HandRule;
import werger.domain.PackEntry;
import werger.domain.SoundClass;

/**
 * The sounds of a pack, and what eDeng's loader accepts with them. The limits repeat those of
 * {@code crates/edeng/src/load} in eDeng, which refuses a whole pack for one entry that breaks them.
 */
record PackInventory(List<String> vowels, List<String> consonants) {
    private static final int MAX_SYMBOL_BYTES = 16;
    private static final int MAX_MATCH_CHARS = 16;
    private static final int MAX_RULE_SOUNDS = 16;

    static PackInventory of(List<PackEntry> entries) {
        return new PackInventory(symbols(entries, SoundClass.VOWEL), symbols(entries, SoundClass.CONSONANT));
    }

    private static List<String> symbols(List<PackEntry> entries, SoundClass soundClass) {
        return entries.stream()
                .flatMap(entry -> entry instanceof PackEntry.Sound sound ? Stream.of(sound) : Stream.empty())
                .filter(sound -> sound.soundClass() == soundClass)
                .map(PackEntry.Sound::symbol)
                .filter(PackInventory::symbolAccepted)
                .distinct()
                .sorted()
                .toList();
    }

    private static boolean symbolAccepted(String symbol) {
        return symbol.getBytes(StandardCharsets.UTF_8).length <= MAX_SYMBOL_BYTES
                && symbol.codePoints().noneMatch(c -> c == 'ˈ' || c == 'ˌ' || c == '#' || Character.isWhitespace(c))
                && !symbol.contains(PackSource.PLACEHOLDER)
                && !Emails.in(symbol);
    }

    boolean accepts(PackEntry.Spelling spelling) {
        Set<String> all = Stream.concat(vowels.stream(), consonants.stream()).collect(Collectors.toSet());
        return spelling.letters().codePointCount(0, spelling.letters().length()) <= MAX_MATCH_CHARS
                && !holdsAddress(spelling)
                && split(spelling.sounds(), all)
                        .filter(sounds -> sounds.size() <= MAX_RULE_SOUNDS)
                        .isPresent()
                && split(spelling.exampleSaid(), all).isPresent();
    }

    /** Whether {@code group}, one run of a reading without whitespace, is made of these sounds. */
    boolean splits(String group) {
        return symbols(group).isPresent();
    }

    /** The sounds {@code group} is made of, each with its stress mark. Empty when it is not made of these sounds. */
    Optional<List<String>> symbols(String group) {
        return split(group, Stream.concat(vowels.stream(), consonants.stream()).collect(Collectors.toSet()));
    }

    PackInventory mapped(UnaryOperator<String> change) {
        return new PackInventory(
                vowels.stream().map(change).toList(),
                consonants.stream().map(change).toList());
    }

    PackInventory without(HandRule.Phoneme sound) {
        return switch (sound.soundClass()) {
            case VOWEL -> new PackInventory(others(vowels, sound.symbol()), consonants);
            case CONSONANT -> new PackInventory(vowels, others(consonants, sound.symbol()));
        };
    }

    private static List<String> others(List<String> symbols, String symbol) {
        return symbols.stream().filter(other -> !other.equals(symbol)).toList();
    }

    static boolean holdsAddress(PackEntry entry) {
        return addressField(entry).isPresent();
    }

    /** The request field of the first text eDeng would get that holds an email address. */
    static Optional<String> addressField(PackEntry entry) {
        Stream<Text> texts = switch (entry) {
            case PackEntry.Sound sound ->
                Stream.of(new Text("symbol", sound.symbol()), new Text("exampleWord", sound.exampleWord()));
            case PackEntry.Spelling spelling ->
                Stream.of(
                        new Text("letters", spelling.letters()),
                        new Text("sounds", String.join("", spelling.sounds())),
                        new Text("exampleWritten", spelling.exampleWritten()),
                        new Text("exampleSaid", String.join("", spelling.exampleSaid())));
        };
        return texts.filter(text -> Emails.in(text.value())).map(Text::field).findFirst();
    }

    private record Text(String field, String value) {}

    /**
     * The sounds the joined {@code elements} split into, longest symbol first. Empty when an element is no sound or the
     * joined text does not split.
     */
    private Optional<List<String>> split(List<String> elements, Set<String> all) {
        return elements.stream().allMatch(element -> isSound(element, all))
                ? split(String.join("", elements), all)
                : Optional.empty();
    }

    private boolean isSound(String element, Set<String> all) {
        return stressed(element) ? vowels.contains(element.substring(1)) : all.contains(element);
    }

    private static boolean stressed(String text) {
        return text.startsWith("ˈ") || text.startsWith("ˌ");
    }

    private Optional<List<String>> split(String text, Set<String> all) {
        List<String> symbols = new ArrayList<>();
        int at = 0;
        while (at < text.length()) {
            int next = after(text, at, all);
            if (next == at) {
                return Optional.empty();
            }
            symbols.add(text.substring(at, next));
            at = next;
        }
        return Optional.of(List.copyOf(symbols));
    }

    /** The end of the sound that starts at {@code at}, or {@code at} when none does. */
    private int after(String text, int at, Set<String> all) {
        boolean stress = stressed(text.substring(at));
        int start = stress ? at + 1 : at;
        String symbol = all.stream()
                .filter(candidate -> text.startsWith(candidate, start))
                .max((a, b) -> Integer.compare(a.length(), b.length()))
                .orElse("");
        boolean fits = !symbol.isEmpty() && (!stress || vowels.contains(symbol));
        return fits ? start + symbol.length() : at;
    }
}
