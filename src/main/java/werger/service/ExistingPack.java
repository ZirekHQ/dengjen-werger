package werger.service;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import werger.domain.PackEntry;
import werger.domain.SoundClass;

/** A pack file that holds nothing but what Werger renders from entries it has. */
record ExistingPack(String text, PackFile.Header header) {
    private static final String STRING = "\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\"";
    private static final Pattern MIN_ENGINE = line("min_engine", STRING);
    private static final Pattern INVENTORY_VERSION = line("inventory_version", "[0-9]++");
    // A hand-edited source may be a literal string; only escapes TOML defines are read.
    private static final Pattern SOURCE = line(
            "source",
            "\"[^\"\\\\\\n]*+(?:\\\\(?:[btnfr\"\\\\]|u[0-9A-Fa-f]{4}|U000[0-9A-Fa-f]{5}|U0010[0-9A-Fa-f]{4})"
                    + "[^\"\\\\\\n]*+)*+\"|'[^'\\n]*+'");

    private static Pattern line(String key, String value) {
        return Pattern.compile("^" + key + " = (" + value + ")$", Pattern.MULTILINE);
    }

    /**
     * Reads {@code text} as the pack of {@code code}. Empty when anything in it differs from what Werger renders from the
     * entries of {@code known} that it names.
     */
    static Optional<ExistingPack> read(String text, String code, List<PackEntry> known) {
        return header(text).map(header -> new ExistingPack(text, header)).filter(pack -> pack.isOwn(code, known));
    }

    private static Optional<PackFile.Header> header(String text) {
        return value(MIN_ENGINE, text)
                .flatMap(minEngine -> value(INVENTORY_VERSION, text)
                        .flatMap(version ->
                                value(SOURCE, text).map(source -> new PackFile.Header(minEngine, version, source))));
    }

    private static Optional<String> value(Pattern line, String text) {
        Matcher matcher = line.matcher(text);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private boolean isOwn(String code, List<PackEntry> known) {
        return PackFile.render(code, known.stream().filter(this::holds).toList(), header)
                .equals(text);
    }

    /** This pack with its inventory version raised by one, where the sounds of {@code entries} are not its own. */
    ExistingPack versionedFor(List<PackEntry> entries) {
        PackInventory next = PackInventory.of(entries);
        boolean same = WordRules.of(text)
                .map(WordRules::inventory)
                .filter(now -> Set.copyOf(now.vowels()).equals(Set.copyOf(next.vowels())))
                .filter(now -> Set.copyOf(now.consonants()).equals(Set.copyOf(next.consonants())))
                .isPresent();
        return same ? this : raised();
    }

    private ExistingPack raised() {
        String version =
                new BigInteger(header.inventoryVersion()).add(BigInteger.ONE).toString();
        return new ExistingPack(text, new PackFile.Header(header.minEngine(), version, header.source()));
    }

    boolean holds(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> listed(sound.soundClass(), PackFile.quoted(sound.symbol()));
            case PackEntry.Spelling spelling -> text.contains("\n" + PackFile.rule(spelling));
        };
    }

    private boolean listed(SoundClass soundClass, String symbol) {
        String key = soundClass == SoundClass.VOWEL ? "vowels" : "consonants";
        return value(line(key, "\\[.*+"), text)
                .filter(array -> Pattern.compile(STRING)
                        .matcher(array)
                        .results()
                        .anyMatch(item -> item.group().equals(symbol)))
                .isPresent();
    }
}
