package werger.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;

/** Which stored entries belong in a language's pack. */
final class PackRows {
    /** What two entries of a pack cannot share. eDeng lowercases the letters of a rule. */
    record Key(boolean sound, String text) {
        static Key of(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Sound s -> new Key(true, s.symbol());
                case PackEntry.Spelling s -> new Key(false, s.letters().toLowerCase(Locale.ROOT));
            };
        }
    }

    private PackRows() {}

    /**
     * Confirmed entries, landed ones waiting again, and a landed entry whose change still waits, unless a newer entry
     * holds its key or reviewers rejected it. A waiting entry gives way to a confirmed one of its key. Of two replaced
     * entries with one key, the one later in {@code rows}, which is the one submitted last, stays. An entry the pack
     * cannot take displaces no other; it may still be in the result, for the caller to leave out.
     */
    static List<PackRow> inPack(List<PackRow> rows) {
        // A change keeps the kind of its entry, so the sounds are settled before the spellings that name them.
        Map<Boolean, List<PackRow>> bySound =
                rows.stream().collect(Collectors.partitioningBy(row -> row.entry() instanceof PackEntry.Sound));
        List<PackRow> sounds = select(bySound.get(true), inventory(bySound.get(true)));
        List<PackRow> spellings = select(bySound.get(false), inventory(sounds));
        return Stream.concat(sounds.stream(), spellings.stream()).toList();
    }

    /**
     * {@link #inPack} for a word file: the manifest names the sounds, so every confirmed sound counts, and spellings
     * share {@code key} when they give the same word.
     */
    static List<PackRow> inWords(List<PackRow> rows, Predicate<PackEntry> takes, Function<PackEntry, Key> key) {
        Map<Boolean, List<PackRow>> bySound =
                rows.stream().collect(Collectors.partitioningBy(row -> row.entry() instanceof PackEntry.Sound));
        List<PackRow> sounds = select(bySound.get(true), row -> true, Key::of);
        List<PackRow> spellings = select(bySound.get(false), row -> takes.test(row.entry()), key);
        return Stream.concat(sounds.stream(), spellings.stream()).toList();
    }

    private static PackInventory inventory(List<PackRow> rows) {
        return PackInventory.of(rows.stream().map(PackRow::entry).toList());
    }

    private static List<PackRow> select(List<PackRow> rows, PackInventory inventory) {
        return select(rows, row -> PackFile.keeps(inventory, row.entry()), Key::of);
    }

    private static List<PackRow> select(List<PackRow> rows, Predicate<PackRow> takes, Function<PackEntry, Key> key) {
        List<PackRow> live = undisplaced(rows.stream().filter(PackRows::live).toList(), takes, key);
        Set<UUID> replaced = live.stream()
                .filter(takes.and(PackRows::confirmed))
                .flatMap(row -> row.replaces().stream())
                .collect(Collectors.toSet());
        Set<Key> taken =
                live.stream().filter(takes).map(row -> key.apply(row.entry())).collect(Collectors.toSet());
        Collection<PackRow> kept = rows.stream()
                .filter(row -> row.state().status() == PackEntryStatus.SUPERSEDED
                        && row.state().landed()
                        && !dead(row))
                .filter(row -> !replaced.contains(row.entry().id()) && !taken.contains(key.apply(row.entry())))
                .collect(Collectors.toMap(
                        row -> key.apply(row.entry()), Function.identity(), (_, later) -> later, LinkedHashMap::new))
                .values();
        return Stream.concat(live.stream(), kept.stream()).toList();
    }

    /**
     * Whether an entry with this status and review round is or was confirmed. A later round follows a confirmation, so
     * an entry that waits or is rejected there counts too.
     */
    static boolean everConfirmed(PackEntryStatus status, int round) {
        return confirmed(status)
                || round > 1 && (status == PackEntryStatus.PENDING_REVIEW || status == PackEntryStatus.REJECTED);
    }

    /** Reviewers rejected the entry, whether or not a person replaced it since. */
    static boolean dead(PackRow row) {
        return row.supersededFrom().orElse(row.state().status()) == PackEntryStatus.REJECTED;
    }

    private static List<PackRow> undisplaced(
            List<PackRow> live, Predicate<PackRow> takes, Function<PackEntry, Key> key) {
        Set<Key> held = live.stream()
                .filter(takes.and(PackRows::confirmed))
                .map(row -> key.apply(row.entry()))
                .collect(Collectors.toSet());
        return live.stream()
                .filter(row -> confirmed(row) || !held.contains(key.apply(row.entry())))
                .toList();
    }

    private static boolean live(PackRow row) {
        return confirmed(row)
                || row.state().status() == PackEntryStatus.PENDING_REVIEW
                        && row.state().landed();
    }

    private static boolean confirmed(PackRow row) {
        return confirmed(row.state().status());
    }

    static boolean confirmed(PackEntryStatus status) {
        return switch (status) {
            case APPROVED, ONE_SPEAKER, LANDED -> true;
            case PENDING_REVIEW, REJECTED, SUPERSEDED -> false;
        };
    }
}
