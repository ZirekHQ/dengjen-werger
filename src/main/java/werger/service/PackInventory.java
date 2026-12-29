package werger.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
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
                && symbol.codePoints().noneMatch(c -> c == 'ˈ' || c == 'ˌ' || c == '#' || Character.isWhitespace(c));
    }

    boolean accepts(PackEntry.Spelling spelling) {
        return spelling.letters().codePointCount(0, spelling.letters().length()) <= MAX_MATCH_CHARS
                && spelling.sounds().size() <= MAX_RULE_SOUNDS
                && says(spelling.sounds())
                && says(spelling.exampleSaid());
    }

    /** Whether every element is a sound, and the joined text still splits into sounds, longest symbol first. */
    private boolean says(List<String> elements) {
        Set<String> all = Stream.concat(vowels.stream(), consonants.stream()).collect(Collectors.toSet());
        return elements.stream().allMatch(element -> isSound(element, all)) && splits(String.join("", elements), all);
    }

    private boolean isSound(String element, Set<String> all) {
        return stressed(element) ? vowels.contains(element.substring(1)) : all.contains(element);
    }

    private static boolean stressed(String text) {
        return text.startsWith("ˈ") || text.startsWith("ˌ");
    }

    private boolean splits(String text, Set<String> all) {
        int at = 0;
        while (at < text.length()) {
            int next = after(text, at, all);
            if (next == at) {
                return false;
            }
            at = next;
        }
        return true;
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
