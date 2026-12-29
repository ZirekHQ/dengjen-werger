package werger.service;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;

/** Which stored entries belong in a language's pack, and which of them a file settles. */
final class PackRows {
    /** What two entries of a pack cannot share. */
    private record Key(boolean sound, String text) {
        static Key of(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Sound s -> new Key(true, s.symbol());
                case PackEntry.Spelling s -> new Key(false, s.letters());
            };
        }
    }

    private PackRows() {}

    /**
     * Confirmed entries, landed ones waiting again, and a landed entry whose change still waits, unless a newer entry
     * holds its key.
     */
    static List<PackRow> inPack(List<PackRow> rows) {
        List<PackRow> live = rows.stream().filter(PackRows::live).toList();
        Set<UUID> replaced = live.stream()
                .filter(PackRows::confirmed)
                .flatMap(row -> row.replaces().stream())
                .collect(Collectors.toSet());
        Set<Key> taken = live.stream().map(row -> Key.of(row.entry())).collect(Collectors.toSet());
        Stream<PackRow> kept = rows.stream()
                .filter(row -> row.state().status() == PackEntryStatus.SUPERSEDED
                        && row.state().landed())
                .filter(row -> !replaced.contains(row.entry().id()) && !taken.contains(Key.of(row.entry())));
        return Stream.concat(live.stream(), kept).toList();
    }

    private static boolean live(PackRow row) {
        return confirmed(row)
                || row.state().status() == PackEntryStatus.PENDING_REVIEW
                        && row.state().landed();
    }

    private static boolean confirmed(PackRow row) {
        return switch (row.state().status()) {
            case APPROVED, ONE_SPEAKER, LANDED -> true;
            case PENDING_REVIEW, REJECTED, SUPERSEDED -> false;
        };
    }

    /** Not landed, yet confirmed at some time, so a file that names it shows that it has landed. */
    static boolean mayHaveLanded(PackRow row) {
        boolean reopened = row.state().status() == PackEntryStatus.PENDING_REVIEW
                && row.state().round() > 1;
        return !row.state().landed() && (confirmed(row) || reopened);
    }
}
