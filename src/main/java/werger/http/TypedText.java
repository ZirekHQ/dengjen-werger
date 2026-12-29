package werger.http;

import java.util.List;
import java.util.regex.Pattern;

/** The checks on a text a volunteer typed. A length counts code points. */
final class TypedText {
    static final int MAX_KEY = 32;
    static final int MAX_EXAMPLE = 100;
    static final int MAX_ELEMENTS = 32;
    static final int MAX_LONG_TEXT = 2000;
    static final int MAX_NAME = 100;

    // String.isBlank misses the no-break spaces and U+0085.
    private static final Pattern BLANK = Pattern.compile("\\p{IsWhite_Space}*+");

    private TypedText() {}

    /** Postgres text stores neither U+0000 nor an unpaired surrogate. */
    static boolean storable(String text) {
        return text.codePoints()
                .noneMatch(c -> c == 0 || (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE));
    }

    static boolean blank(String text) {
        return BLANK.matcher(text).matches();
    }

    static boolean fits(String text, int max) {
        return text.codePointCount(0, text.length()) <= max;
    }

    static boolean filled(String text, int max) {
        return text != null && !blank(text) && storable(text) && fits(text, max);
    }

    /** A symbol, letters or a sound, which hold no control character. */
    static boolean key(String text) {
        return filled(text, MAX_KEY) && text.codePoints().noneMatch(Character::isISOControl);
    }

    static boolean keys(List<String> texts) {
        return listed(texts) && texts.stream().allMatch(TypedText::key);
    }

    static boolean examples(List<String> texts) {
        return listed(texts) && texts.stream().allMatch(text -> filled(text, MAX_EXAMPLE));
    }

    private static boolean listed(List<String> texts) {
        return texts != null && !texts.isEmpty() && texts.size() <= MAX_ELEMENTS;
    }
}
