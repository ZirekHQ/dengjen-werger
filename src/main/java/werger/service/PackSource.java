package werger.service;

import java.util.List;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** A pack's {@code source} line: every part once, sorted, joined with {@code "; "}. */
final class PackSource {
    private static final String FALLBACK = "Knowledge of volunteers on Werger";
    private static final Pattern SEPARATOR = Pattern.compile("; ");
    private static final Pattern ESCAPE = Pattern.compile("\\\\(?:u([0-9A-Fa-f]{4})|U([0-9A-Fa-f]{8})|(.))");
    // eDeng's audit refuses a source that starts with "replace", and any file that holds PLACEHOLDER.
    private static final Pattern BEFORE_FIRST_WORD = Pattern.compile("^[^\\p{IsAlphabetic}\\p{N}]+");
    private static final Pattern PLACEHOLDER_START =
            Pattern.compile("REPLACE|(?i)replace(?![\\p{IsAlphabetic}\\p{N}])");
    static final String PLACEHOLDER = "REPLACE:";

    private PackSource() {}

    /**
     * The TOML literal that names the parts of {@code line}, the file's own literal, and of {@code contributed}. A
     * contributed part that names no source is left out. The fallback text is left out of both and stands only when no
     * other part remains; no other part of the file is dropped.
     */
    static String merged(Optional<String> line, List<String> contributed) {
        Stream<String> filed = line.stream().map(PackSource::decoded).flatMap(PackSource::parts);
        Stream<String> added = contributed.stream().flatMap(PackSource::parts).filter(PackSource::namesASource);
        String joined = Stream.concat(filed, added)
                .filter(part -> !part.equals(FALLBACK))
                .distinct()
                .sorted()
                .collect(Collectors.joining("; "));
        return PackFile.quoted(joined.isEmpty() ? FALLBACK : joined);
    }

    private static Stream<String> parts(String sources) {
        return SEPARATOR.splitAsStream(sources).map(String::strip).filter(part -> !part.isEmpty());
    }

    private static boolean namesASource(String part) {
        String unmasked = part.replace(Emails.MASK, "");
        String words = BEFORE_FIRST_WORD.matcher(unmasked).replaceFirst("");
        return !words.isEmpty() && !PLACEHOLDER_START.matcher(words).lookingAt() && !part.contains(PLACEHOLDER);
    }

    /** The text of a TOML basic or literal string. */
    private static String decoded(String literal) {
        String inside = literal.substring(1, literal.length() - 1);
        return literal.startsWith("'")
                ? inside
                : ESCAPE.matcher(inside).replaceAll(escape -> Matcher.quoteReplacement(unescaped(escape)));
    }

    private static String unescaped(MatchResult escape) {
        String hex = Optional.ofNullable(escape.group(1)).orElse(escape.group(2));
        if (hex != null) {
            return Character.toString(Integer.parseInt(hex, 16));
        }
        return switch (escape.group(3)) {
            case "b" -> "\b";
            case "t" -> "\t";
            case "n" -> "\n";
            case "f" -> "\f";
            case "r" -> "\r";
            default -> escape.group(3);
        };
    }
}
