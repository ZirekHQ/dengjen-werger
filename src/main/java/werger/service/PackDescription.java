package werger.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/** The body of a pack's pull request. Everything a volunteer wrote stands in one code block. */
final class PackDescription {
    // GitHub refuses a body over 65536 characters; the margin leaves room for the intro and the fence.
    private static final int MAX_BLOCK = 60_000;
    private static final String INTRO = "Language pack entries from volunteers on Werger. A second speaker approved"
            + " each one, except those listed under \"One speaker only\".\n\n";

    private PackDescription() {}

    /**
     * Names what a reviewer has to check: {@code rows} are the pack's entries, {@code dropped} those the file on main
     * holds and this one cannot, {@code people} the submitters.
     */
    static String of(
            List<PackRow> rows, List<PackRow> dropped, List<Contributor> people, Optional<String> borrowedVoice) {
        String text = Stream.of(
                        Optional.of("Licence: " + PackFile.LICENCE),
                        borrowedVoice.map(key -> "heard only in the borrowed voice `" + key + "`"),
                        section("Left out of the pack:", dropped.stream().map(row -> line(row.entry()))),
                        section("One speaker only:", oneSpeaker(rows)),
                        section("Credits:", credits(people)),
                        section("Sources:", people.stream().map(Contributor::sources)))
                .flatMap(Optional::stream)
                .collect(Collectors.joining("\n\n"));
        return INTRO + CodeBlock.of(cut(text));
    }

    private static Optional<String> section(String title, Stream<String> lines) {
        List<String> all = new ArrayList<>(List.of(title));
        lines.forEach(all::add);
        return all.size() == 1 ? Optional.empty() : Optional.of(String.join("\n", all));
    }

    private static Stream<String> oneSpeaker(List<PackRow> rows) {
        return rows.stream().filter(row -> row.state().oneSpeaker()).map(row -> line(row.entry()));
    }

    private static String line(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> "sound " + sound.symbol() + " (" + Emails.mask(sound.exampleWord()) + ")";
            case PackEntry.Spelling spelling ->
                "spelling " + spelling.letters() + " (" + Emails.mask(spelling.exampleWritten()) + ")";
        };
    }

    private static Stream<String> credits(List<Contributor> people) {
        return people.stream()
                .flatMap(person -> name(person.credit()).stream())
                .distinct()
                .sorted();
    }

    static Optional<String> name(Credit credit) {
        return switch (credit) {
            case Credit.Named(String name) -> Optional.of(name);
            case Credit.Alias(String alias) -> Optional.of(alias);
            case Credit.None _ -> Optional.empty();
        };
    }

    private static String cut(String text) {
        if (text.length() <= MAX_BLOCK) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(MAX_BLOCK - 1)) ? MAX_BLOCK - 1 : MAX_BLOCK;
        return text.substring(0, end);
    }
}
