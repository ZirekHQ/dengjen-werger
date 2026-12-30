package werger.domain;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * An installed voice that can speak a language which has none of its own.
 *
 * @param key the key the voice is installed under
 * @param language the language the voice was made for
 * @param soundSet the phoneme symbols the voice accepts
 */
public record BaseVoice(String key, String language, Set<String> soundSet) {
    public BaseVoice {
        soundSet = Set.copyOf(soundSet);
    }

    /**
     * The form of {@code symbol} that this voice reads, or empty.
     *
     * <p>The symbol as given wins when the set holds it, or each of its code points. Otherwise each character of its
     * NFC form is taken as the canonically equal symbol of the set, or else as its decomposed characters. That form
     * counts only if the engine, which takes the longest symbol first, reads the same symbols back.
     */
    public Optional<String> formOf(String symbol) {
        return holdsAsGiven(symbol) ? Optional.of(symbol) : respelled(symbol);
    }

    private boolean holdsAsGiven(String symbol) {
        return soundSet.contains(symbol)
                || !symbol.isEmpty() && symbol.codePoints().allMatch(c -> soundSet.contains(Character.toString(c)));
    }

    private Optional<String> respelled(String symbol) {
        List<Optional<List<String>>> spelled =
                nfc(symbol).codePoints().mapToObj(this::spelled).toList();
        if (!spelled.stream().allMatch(Optional::isPresent)) {
            return Optional.empty();
        }
        List<String> parts =
                spelled.stream().flatMap(part -> part.orElseThrow().stream()).toList();
        return !parts.isEmpty() && readsBack(parts) ? Optional.of(String.join("", parts)) : Optional.empty();
    }

    private Optional<List<String>> spelled(int character) {
        String whole = Character.toString(character);
        Optional<List<String>> one = held(whole).map(List::of);
        return one.isPresent() ? one : decomposed(whole);
    }

    private Optional<List<String>> decomposed(String character) {
        List<Optional<String>> parts = Normalizer.normalize(character, Normalizer.Form.NFD)
                .codePoints()
                .mapToObj(c -> held(Character.toString(c)))
                .toList();
        return parts.stream().allMatch(Optional::isPresent)
                ? Optional.of(parts.stream().map(Optional::orElseThrow).toList())
                : Optional.empty();
    }

    /** The symbol of the set that is canonically equal to {@code text}; the lowest one if there are several. */
    private Optional<String> held(String text) {
        String wanted = nfc(text);
        return soundSet.stream().filter(sound -> nfc(sound).equals(wanted)).min(Comparator.naturalOrder());
    }

    private boolean readsBack(List<String> parts) {
        String text = String.join("", parts);
        int at = 0;
        for (String part : parts) {
            if (!part.equals(longestAt(text, at))) {
                return false;
            }
            at += part.length();
        }
        return true;
    }

    private String longestAt(String text, int at) {
        return soundSet.stream()
                .filter(sound -> text.startsWith(sound, at))
                .max(Comparator.comparingInt(String::length))
                .orElse("");
    }

    private static String nfc(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }
}
