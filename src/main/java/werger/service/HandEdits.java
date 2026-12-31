package werger.service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.toml.TomlMapper;
import werger.adapters.db.PackEntryRepo;
import werger.domain.HandRule;
import werger.domain.PackEntry;
import werger.domain.PackRow;
import werger.domain.SoundClass;
import werger.ports.PackTarget;

/** Reads the manifest and the word files of a language as a person may have written them. */
final class HandEdits implements HandCheck {
    private static final Logger LOG = LoggerFactory.getLogger(HandEdits.class);

    private final PackTarget target;
    private final PackEntryRepo entries;

    HandEdits(PackTarget target, PackEntryRepo entries) {
        this.target = target;
        this.entries = entries;
    }

    @Override
    public Optional<Boolean> holds(PackEntry entry) {
        try {
            return target.current(entry.language()).fold(_ -> Optional.empty(), manifest -> in(manifest, entry));
        } catch (DataAccessException e) {
            // The message can carry SQL and stored values, so only the type is logged.
            LOG.warn("a hand-edited pack could not be read: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<Boolean> in(PackTarget.Snapshot manifest, PackEntry entry) {
        if (manifest.content().isEmpty()) {
            return Optional.of(false);
        }
        String text = manifest.content().orElseThrow();
        List<PackRow> rows = entries.packRows(entry.language());
        List<PackEntry> known = rows.stream().map(PackRow::entry).toList();
        // A file Werger wrote has been settled already.
        boolean ours = ExistingPack.read(text, entry.language(), known).isPresent();
        Optional<Boolean> listed = ours ? Optional.of(false) : inManifestAsItsOwn(text, entry, rows);
        // A word file Werger wrote is settled only beside a hand-written manifest that names its sounds.
        Optional<WordRules> rules = WordRules.of(text);
        boolean settles = !ours && rules.isPresent();
        Optional<Boolean> volunteers =
                inVolunteers(manifest, entry, rows, content -> settles && WordFile.wrote(content, known));
        return either(either(listed, volunteers), inHandList(manifest, entry, rows, rules));
    }

    private Optional<Boolean> inVolunteers(
            PackTarget.Snapshot manifest, PackEntry entry, List<PackRow> rows, Predicate<String> settled) {
        return target.beside(manifest, WordFile.NAME)
                .fold(
                        _ -> Optional.empty(),
                        words -> inWordsAsItsOwn(
                                words.content().filter(settled.negate()).stream()
                                        .flatMap(String::lines),
                                entry,
                                rows,
                                HandEdits::sameWord));
    }

    private Optional<Boolean> inHandList(
            PackTarget.Snapshot manifest, PackEntry entry, List<PackRow> rows, Optional<WordRules> rules) {
        if (!(entry instanceof PackEntry.Spelling)) {
            return Optional.of(false);
        }
        return target.beside(manifest, HandList.NAME)
                .fold(
                        _ -> Optional.empty(),
                        list -> inWordsAsItsOwn(
                                list.content().stream().flatMap(HandList::rows), entry, rows, sameWordUnder(rules)));
    }

    /** Also the same word when the pack folds both to one key, as the publisher compares them. */
    private static BiPredicate<String, PackEntry.Spelling> sameWordUnder(Optional<WordRules> rules) {
        return (written, spelling) -> sameWord(written, spelling)
                || rules.filter(r -> r.key(written).equals(r.key(spelling))).isPresent();
    }

    /**
     * A row that a withdrawal gives back to a landed entry does not count for the change that replaces it. A change of
     * capital letters makes another word for eDeng, so a row that has the new word does count.
     */
    private static Optional<Boolean> inWordsAsItsOwn(
            Stream<String> lines,
            PackEntry entry,
            List<PackRow> rows,
            BiPredicate<String, PackEntry.Spelling> sameWord) {
        Optional<String> own =
                replaced(entry, rows).filter(older -> sameExample(older, entry)).flatMap(HandEdits::example);
        if (own.isPresent() && own.equals(example(entry))) {
            return Optional.of(false);
        }
        return inWords(
                lines,
                entry,
                sameWord.and((written, _) ->
                        own.filter(PackEntry.storedForm(written)::equals).isEmpty()));
    }

    private static Optional<String> example(PackEntry entry) {
        return entry instanceof PackEntry.Spelling spelling ? Optional.of(spelling.exampleWritten()) : Optional.empty();
    }

    private static boolean sameExample(PackEntry older, PackEntry entry) {
        return older instanceof PackEntry.Spelling before
                && entry instanceof PackEntry.Spelling after
                && sameRow(before.exampleWritten(), String.join("", before.exampleSaid()), after);
    }

    /**
     * A rule that a withdrawal gives back to a landed entry does not count for the change that replaces it, unless the
     * rule has the example of the change.
     */
    private static Optional<Boolean> inManifestAsItsOwn(String text, PackEntry entry, List<PackRow> rows) {
        return replaced(entry, rows)
                .filter(older -> sameRule(older, entry))
                .map(older -> search(text, manifest -> hasNewExample(manifest, older, entry)))
                .orElseGet(() -> search(text, manifest -> has(manifest, entry)));
    }

    private static boolean sameRule(PackEntry older, PackEntry entry) {
        return older instanceof PackEntry.Spelling before && entry instanceof PackEntry.Spelling after
                ? sameRule(before.letters(), String.join("", before.sounds()), after)
                : HandRule.of(older).equals(HandRule.of(entry));
    }

    private static boolean sameRule(String letters, String sounds, PackEntry.Spelling spelling) {
        return lower(letters).equals(lower(spelling.letters()))
                && bare(sounds).equals(bare(String.join("", spelling.sounds())));
    }

    private static boolean hasNewExample(JsonNode manifest, PackEntry older, PackEntry entry) {
        return entry instanceof PackEntry.Spelling after
                && !sameExample(older, entry)
                && rules(manifest, after)
                        .flatMap(rule -> rule.path("examples").valueStream())
                        .anyMatch(example -> sameRow(text(example.path(0)), text(example.path(1)), after));
    }

    /** The landed entry that {@code entry} stands in for. */
    private static Optional<PackEntry> replaced(PackEntry entry, List<PackRow> rows) {
        return rows.stream()
                .filter(row -> row.entry().id().equals(entry.id()))
                .flatMap(row -> row.replaces().stream())
                .flatMap(id -> rows.stream()
                        .filter(older -> older.entry().id().equals(id))
                        .filter(older -> older.state().landed()))
                .map(PackRow::entry)
                .findFirst();
    }

    private static Optional<Boolean> either(Optional<Boolean> one, Optional<Boolean> other) {
        if (one.orElse(false) || other.orElse(false)) {
            return Optional.of(true);
        }
        return one.flatMap(_ -> other);
    }

    private static boolean has(JsonNode manifest, PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> listed(manifest, sound);
            case PackEntry.Spelling spelling ->
                rules(manifest, spelling).findAny().isPresent();
        };
    }

    private static Optional<Boolean> search(String text, Predicate<JsonNode> found) {
        try {
            return Optional.of(found.test(new TomlMapper().readTree(text)));
        } catch (JacksonException e) {
            // The message quotes the file, so only the type is logged.
            LOG.warn("a pack manifest does not parse: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static boolean listed(JsonNode manifest, PackEntry.Sound sound) {
        String key = sound.soundClass() == SoundClass.VOWEL ? "vowels" : "consonants";
        return manifest.path("inventory")
                .path(key)
                .valueStream()
                .anyMatch(item -> text(item).equals(sound.symbol()));
    }

    private static Stream<JsonNode> rules(JsonNode manifest, PackEntry.Spelling spelling) {
        return manifest.path("pass")
                .valueStream()
                .flatMap(pass -> pass.path("rule").valueStream())
                .filter(rule -> sameRule(text(rule.path("match")), text(rule.path("sounds")), spelling));
    }

    /**
     * Sounds have no words to look for. A line without a tab is no row, so when it contains the example word the answer
     * is unknown.
     */
    private static Optional<Boolean> inWords(
            Stream<String> lines, PackEntry entry, BiPredicate<String, PackEntry.Spelling> sameWord) {
        if (!(entry instanceof PackEntry.Spelling spelling)) {
            return Optional.of(false);
        }
        List<String[]> rows = lines.filter(line -> !line.isBlank() && !line.startsWith("#"))
                .map(line -> line.split("\t"))
                .toList();
        if (rows.stream()
                .anyMatch(row -> row.length > 1 && sameWord.test(row[0], spelling) && sameSaid(row[1], spelling))) {
            return Optional.of(true);
        }
        return rows.stream().anyMatch(row -> row.length == 1 && mayBe(row[0], spelling))
                ? Optional.empty()
                : Optional.of(false);
    }

    private static boolean mayBe(String line, PackEntry.Spelling spelling) {
        return lower(PackEntry.storedForm(line)).contains(lower(spelling.exampleWritten()));
    }

    private static boolean sameRow(String written, String said, PackEntry.Spelling spelling) {
        return sameWord(written, spelling) && sameSaid(said, spelling);
    }

    private static boolean sameWord(String written, PackEntry.Spelling spelling) {
        return lower(PackEntry.storedForm(written)).equals(lower(spelling.exampleWritten()));
    }

    private static boolean sameSaid(String said, PackEntry.Spelling spelling) {
        return bare(said).equals(bare(String.join("", spelling.exampleSaid())));
    }

    private static String text(JsonNode node) {
        return Stream.of(node)
                .filter(JsonNode::isString)
                .map(value -> PackEntry.storedForm(value.stringValue()))
                .findFirst()
                .orElse("");
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    /** A reading without its slashes and spaces. */
    private static String bare(String reading) {
        return PackEntry.storedForm(reading).replaceAll("[/\\p{IsWhite_Space}]", "");
    }
}
