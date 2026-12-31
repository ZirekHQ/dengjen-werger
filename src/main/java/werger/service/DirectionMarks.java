package werger.service;

import java.util.regex.Pattern;

/** The invisible characters that change the direction of the text around them. A zero-width joiner is not one. */
public final class DirectionMarks {
    private static final Pattern MARK = Pattern.compile("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");

    private DirectionMarks() {}

    /** Whether the text holds one of the marks. */
    public static boolean in(String text) {
        return MARK.matcher(text).find();
    }
}
