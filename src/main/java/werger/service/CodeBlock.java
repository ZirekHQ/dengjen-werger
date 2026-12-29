package werger.service;

import java.util.regex.Pattern;

/**
 * Markdown that shows volunteers' text as typed. Outside a code block an {@code @name} in it would notify that GitHub
 * user.
 */
final class CodeBlock {
    private static final Pattern BACKTICKS = Pattern.compile("`+");

    private CodeBlock() {}

    /** {@code text} in a fence longer than any run of backticks in it, so it cannot close the block. */
    static String of(String text) {
        int longestRun = BACKTICKS
                .matcher(text)
                .results()
                .mapToInt(match -> match.end() - match.start())
                .max()
                .orElse(0);
        String fence = "`".repeat(Math.max(3, longestRun + 1));
        return fence + "\n" + text + "\n" + fence + "\n";
    }
}
