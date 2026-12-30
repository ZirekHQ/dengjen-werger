package werger.service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/** The body of a pack's pull request. Everything a volunteer wrote stands in one code block. */
final class PackDescription {
    // GitHub refuses a body over 65536 characters; the margin leaves room for the intro, the fence and the titles.
    private static final int MAX_BLOCK = 60_000;
    private static final String INTRO = "Language pack entries from volunteers on Werger. A second speaker approved"
            + " each one, except those listed under \"One speaker only\".";
    private static final String CUT_INTRO = " That list is cut short here, so it does not name all of them.";

    private static final String WORDS_INTRO = "Words from volunteers on Werger. A second speaker approved each one,"
            + " except those listed under \"One speaker only\". eDeng's check stops when a word is also in `words.tsv`,"
            + " and its error names the word and both files. When `language.toml` has no `[[data]]` entry for"
            + " `volunteers.tsv`, a maintainer adds it with `licence = \"CC0-1.0\"` in a pull request of its own and"
            + " merges that first: Werger overwrites commits on this branch.";

    private PackDescription() {}

    /**
     * The body for a word file. The file holds words only, so the body also carries each letter rule and sound for the
     * maintainer to check against the hand-written manifest.
     */
    static String ofWords(
            List<PackRow> rows, List<PackRow> leftOut, List<Contributor> people, Optional<String> borrowedVoice) {
        String head = head(borrowedVoice);
        Room room = new Room(MAX_BLOCK - head.length());
        Section credits = room.fit("Credits:", credits(people));
        Section sources = room.fit("Sources:", people.stream().map(Contributor::sources));
        Section oneSpeaker = room.fit("One speaker only:", oneSpeaker(rows));
        Section dropped = room.fit("Left out of the pack:", leftOut.stream().map(row -> line(row.entry())));
        Section letters = room.fit("Letter rules to check against the hand-written rules:", letterRules(rows));
        Section sounds = room.fit("Sounds to check against the hand-written rules:", sounds(rows));
        return body(WORDS_INTRO, head, oneSpeaker, List.of(oneSpeaker, dropped, letters, sounds, credits, sources));
    }

    private static Stream<String> letterRules(List<PackRow> rows) {
        return rows.stream()
                .flatMap(row -> row.entry() instanceof PackEntry.Spelling s ? Stream.of(s) : Stream.empty())
                .map(s -> Emails.masked(s.letters()) + " -> " + Emails.masked(String.join("", s.sounds())) + " ("
                        + Emails.masked(s.exampleWritten()) + " /" + Emails.masked(String.join("", s.exampleSaid()))
                        + "/)");
    }

    private static Stream<String> sounds(List<PackRow> rows) {
        return rows.stream()
                .flatMap(row -> row.entry() instanceof PackEntry.Sound s ? Stream.of(s) : Stream.empty())
                .map(s -> s.soundClass().name().toLowerCase(Locale.ROOT) + " " + Emails.masked(s.symbol()) + " ("
                        + Emails.masked(s.exampleWord()) + ")");
    }

    private static String head(Optional<String> borrowedVoice) {
        return Stream.concat(
                        Stream.of("Licence: " + PackFile.LICENCE),
                        borrowedVoice.map(key -> "heard only in the borrowed voice `" + key + "`").stream())
                .collect(Collectors.joining("\n\n"));
    }

    private static String body(String intro, String head, Section oneSpeaker, List<Section> sections) {
        String text = Stream.concat(Stream.of(head), sections.stream().flatMap(section -> section.text().stream()))
                .collect(Collectors.joining("\n\n"));
        return intro + (oneSpeaker.cut() ? CUT_INTRO : "") + "\n\n" + CodeBlock.of(text);
    }

    /**
     * Names what a reviewer has to check: {@code rows} are the pack's entries, {@code dropped} those the file on main
     * holds and this one cannot, {@code people} the submitters. Past the length limit, the lists of entries are cut
     * before the credits and the sources, and each cut list says how many lines it leaves out.
     */
    static String of(
            List<PackRow> rows, List<PackRow> dropped, List<Contributor> people, Optional<String> borrowedVoice) {
        String head = head(borrowedVoice);
        Room room = new Room(MAX_BLOCK - head.length());
        Section credits = room.fit("Credits:", credits(people));
        Section sources = room.fit("Sources:", people.stream().map(Contributor::sources));
        Section oneSpeaker = room.fit("One speaker only:", oneSpeaker(rows));
        Section leftOut = room.fit("Left out of the pack:", dropped.stream().map(row -> line(row.entry())));
        return body(INTRO, head, oneSpeaker, List.of(oneSpeaker, leftOut, credits, sources));
    }

    private record Section(Optional<String> text, boolean cut) {}

    /** The characters still free in the body. */
    private static final class Room {
        private int left;

        Room(int left) {
            this.left = left;
        }

        /** The title and the leading lines that fit, then the number of the others. Empty without any line. */
        Section fit(String title, Stream<String> content) {
            List<String> lines = content.toList();
            if (lines.isEmpty()) {
                return new Section(Optional.empty(), false);
            }
            int shown = 0;
            left -= title.length();
            while (shown < lines.size() && lines.get(shown).length() < left) {
                left -= lines.get(shown++).length() + 1;
            }
            long others = lines.stream().skip(shown).flatMap(String::lines).count();
            Stream<String> note = others == 0
                    ? Stream.empty()
                    : Stream.of("(" + others + " more lines left out: this text is too long)");
            String text = Stream.of(Stream.of(title), lines.stream().limit(shown), note)
                    .flatMap(part -> part)
                    .collect(Collectors.joining("\n"));
            return new Section(Optional.of(text), others > 0);
        }
    }

    private static Stream<String> oneSpeaker(List<PackRow> rows) {
        return rows.stream().filter(row -> row.state().oneSpeaker()).map(row -> line(row.entry()));
    }

    private static String line(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> "sound " + sound.symbol() + " (" + Emails.masked(sound.exampleWord()) + ")";
            case PackEntry.Spelling spelling ->
                "spelling " + spelling.letters() + " (" + Emails.masked(spelling.exampleWritten()) + ")";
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
}
