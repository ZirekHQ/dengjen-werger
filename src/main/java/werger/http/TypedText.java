package werger.http;

import java.util.List;
import java.util.regex.Pattern;
import werger.domain.PackEntry;

/** The checks on a text a volunteer typed. A length counts code points. */
final class TypedText {
    static final int MAX_KEY = 32;
    static final int MAX_EXAMPLE = 100;
    static final int MAX_ELEMENTS = 32;
    static final int MAX_LONG_TEXT = 2000;
    static final int MAX_NAME = 100;

    // No code point decomposes into more than this many, so NFC cannot shorten a text by a larger factor.
    static final int MAX_NFC_SHRINK = 4;

    // White_Space lacks U+001C to U+001F, which strip() removes; Java's white space lacks the no-break spaces and
    // U+0085.
    private static final Pattern BLANK = Pattern.compile("[\\p{IsWhite_Space}\\p{javaWhitespace}]*+");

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
        return present(text) && fits(text, max);
    }

    /** A text of an entry, whose limit counts the form that is stored. */
    static boolean entryText(String text, int max) {
        return present(text) && storedFormFits(text.strip(), max);
    }

    // NFC takes quadratic time on a long run of combining marks, so a text that cannot fit is never normalized.
    private static boolean storedFormFits(String stripped, int max) {
        return fits(stripped, MAX_NFC_SHRINK * max) && fits(PackEntry.storedForm(stripped), max);
    }

    private static boolean present(String text) {
        return text != null && !blank(text) && storable(text);
    }

    /** A symbol, letters or a sound. */
    static boolean key(String text) {
        return spoken(text, MAX_KEY);
    }

    static boolean keys(List<String> texts) {
        return listed(texts) && texts.stream().allMatch(TypedText::key);
    }

    static boolean examples(List<String> texts) {
        return listed(texts) && texts.stream().allMatch(text -> spoken(text, MAX_EXAMPLE));
    }

    // The site plays a symbol, a sound and a spoken example as phonemes, and dengjen refuses a tab in phonemes.
    private static boolean spoken(String text, int max) {
        return entryText(text, max) && text.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean listed(List<String> texts) {
        return texts != null && !texts.isEmpty() && texts.size() <= MAX_ELEMENTS;
    }
}
