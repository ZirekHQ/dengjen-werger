package werger.service;

import java.util.regex.Pattern;

/** Email addresses in volunteer text, which never reach a public file or pull request. */
final class Emails {
    static final String MASK = "[email removed]";

    // The domain needs a dot, since spellings also use @ as a letter.
    private static final Pattern ADDRESS = Pattern.compile("(?<![^\\s@])[^\\s@]++@[^\\s@.]*+\\.[^\\s@]++");

    private Emails() {}

    static boolean in(String text) {
        return ADDRESS.matcher(text).find();
    }

    static String masked(String text) {
        return ADDRESS.matcher(text).replaceAll(MASK);
    }
}
