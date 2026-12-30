package werger.domain;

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

    /** True when the set holds the symbol, or each code point of a symbol that is not empty. */
    public boolean accepts(String symbol) {
        return soundSet.contains(symbol)
                || !symbol.isEmpty() && symbol.codePoints().allMatch(c -> soundSet.contains(Character.toString(c)));
    }
}
