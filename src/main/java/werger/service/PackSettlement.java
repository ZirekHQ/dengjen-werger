package werger.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;

/**
 * Decides from the file on the default branch which entries are in the pack. For each key the file holds, the entry it
 * names is the only landed one. That entry stands in the pack until a later change of it is confirmed, and is live
 * again when every later change is rejected or withdrawn.
 */
final class PackSettlement {
    /** A live entry first, then the one submitted last. */
    static final Comparator<PackRow> PREFERENCE = Comparator.<PackRow, Boolean>comparing(PackSettlement::live)
            .thenComparing(row -> row.entry().submittedAt())
            .thenComparing(PackSettlement::id);

    private final Map<UUID, PackRow> read;
    private final Map<UUID, PackRow> now;
    private final Map<UUID, PackRow> next;
    private final Set<UUID> replaced;
    // Entries that a later run settles together with the one that changed during this run.
    private final Set<UUID> deferred = new HashSet<>();
    private final Holding holding;
    private boolean leftForLater;

    /**
     * How a file is read: whether it names an entry, which entries it cannot tell apart, which of those is the one it
     * holds, and whether a landed entry stays landed while its change is open.
     */
    record Holding(
            Predicate<PackEntry> held,
            Function<PackEntry, PackRows.Key> key,
            Comparator<PackRow> preference,
            Predicate<PackEntry> keptWhileOpen) {
        /** A file that names each of its entries. */
        static Holding naming(Predicate<PackEntry> held) {
            return new Holding(held, PackRows.Key::of, PREFERENCE, _ -> false);
        }
    }

    private PackSettlement(List<PackRow> read, List<PackRow> now, Holding holding) {
        this.read = byId(read);
        this.now = byId(now);
        this.next = byId(now);
        this.replaced = now.stream().flatMap(row -> row.supersedes().stream()).collect(Collectors.toSet());
        this.holding = holding;
    }

    /**
     * The rows to store, those that stop being live first. {@code read} are the rows as they were when the run began,
     * {@code now} the same rows locked for this change, and {@code held} says whether the file names an entry. An entry
     * whose status, mark or round differs between the two is left for a later run, with all that hangs on it.
     */
    static List<PackRow> changes(List<PackRow> read, List<PackRow> now, Predicate<PackEntry> held) {
        return changes(read, now, Holding.naming(held));
    }

    static List<PackRow> changes(List<PackRow> read, List<PackRow> now, Holding holding) {
        return settled(read, now, holding).changes();
    }

    /**
     * The rows to store, and whether that settles everything: {@code complete} is false when something was left for a
     * later run.
     */
    record Settled(List<PackRow> changes, boolean complete) {}

    static Settled settled(List<PackRow> read, List<PackRow> now, Holding holding) {
        PackSettlement settlement = new PackSettlement(read, now, holding);
        List<PackRow> winners = settlement.winners();
        Set<UUID> ids = winners.stream().map(PackSettlement::id).collect(Collectors.toSet());
        winners.forEach(winner -> settlement.land(winner, ids));
        settlement.dropUnheld();
        return new Settled(settlement.changed(), !settlement.leftForLater);
    }

    private static Map<UUID, PackRow> byId(List<PackRow> rows) {
        Map<UUID, PackRow> map = new LinkedHashMap<>();
        rows.forEach(row -> map.put(id(row), row));
        return map;
    }

    private static UUID id(PackRow row) {
        return row.entry().id();
    }

    /** One entry for each key the file holds. */
    private List<PackRow> winners() {
        List<PackRow> held = now.values().stream()
                .filter(row -> mayBeInFile(row) && holding.held().test(row.entry()))
                .toList();
        Set<PackRows.Key> reserved =
                held.stream().filter(this::awaited).map(this::key).collect(Collectors.toSet());
        return List.copyOf(held.stream()
                .filter(row -> !reserved.contains(key(row)) || row.state().landed() || succeedsAwaited(row))
                .collect(Collectors.toMap(
                        this::key,
                        row -> row,
                        (a, b) -> holding.preference().compare(a, b) >= 0 ? a : b,
                        LinkedHashMap::new))
                .values());
    }

    private PackRows.Key key(PackRow row) {
        return holding.key().apply(row.entry());
    }

    /** A landed entry whose change is open, until the file holds a confirmed one. */
    private boolean awaited(PackRow row) {
        if (!row.state().landed()
                || row.state().status() != PackEntryStatus.SUPERSEDED
                || !holding.keptWhileOpen().test(row.entry())) {
            return false;
        }
        List<PackRow> open = now.values().stream()
                .filter(change -> live(change) && ancestors(change).contains(id(row)))
                .toList();
        return !open.isEmpty() && open.stream().noneMatch(this::takesOver);
    }

    private boolean takesOver(PackRow change) {
        return PackRows.confirmed(change.state().status()) && holding.held().test(change.entry());
    }

    private boolean succeedsAwaited(PackRow row) {
        return ancestors(row).stream().map(now::get).anyMatch(older -> older != null && awaited(older));
    }

    /**
     * Whether Werger can have written this entry into a file that has merged: it has landed, or was confirmed at some
     * time. An entry withdrawn before it was seen to land stays out.
     */
    private boolean mayBeInFile(PackRow row) {
        if (row.state().landed()) {
            return true;
        }
        boolean withdrawn = row.state().status() == PackEntryStatus.SUPERSEDED && !replaced.contains(id(row));
        PackEntryStatus status = row.supersededFrom().orElse(row.state().status());
        boolean reopened = row.state().round() > 1
                && (status == PackEntryStatus.PENDING_REVIEW || status == PackEntryStatus.REJECTED);
        return !withdrawn && (PackRows.confirmed(status) || reopened);
    }

    private void land(PackRow winner, Set<UUID> winners) {
        Set<UUID> ancestors = ancestors(winner);
        List<PackRow> gone = now.values().stream()
                .filter(row -> !winners.contains(id(row)))
                .filter(row -> displaced(row, winner, ancestors.contains(id(row))))
                .toList();
        if (stale(winner) || gone.stream().anyMatch(this::stale)) {
            gone.forEach(row -> deferred.add(id(row)));
            leftForLater = true;
            return;
        }
        next.put(id(winner), landed(next.get(id(winner))));
        gone.forEach(row -> next.put(id(row), outOfPack(next.get(id(row)), ancestors.contains(id(row)))));
        gone.forEach(row -> repoint(row, ancestors.contains(id(row)) ? Optional.of(id(winner)) : Optional.empty()));
        if (next.get(id(winner)).state().status() == PackEntryStatus.SUPERSEDED) {
            standIn(winner, ancestors);
        }
    }

    /** A landed entry of the winner's key, or one the winner replaced that is landed or was restored meanwhile. */
    private boolean displaced(PackRow row, PackRow winner, boolean ancestor) {
        if (!ancestor && awaited(row)) {
            return false;
        }
        boolean sameKey = key(row).equals(key(winner));
        return row.state().landed() ? sameKey || ancestor : ancestor && live(row);
    }

    private Set<UUID> ancestors(PackRow row) {
        return Stream.iterate(
                        row.supersedes(),
                        Optional::isPresent,
                        id -> Optional.ofNullable(now.get(id.orElseThrow())).flatMap(PackRow::supersedes))
                .map(Optional::orElseThrow)
                .collect(Collectors.toSet());
    }

    private UUID root(PackRow row) {
        return Stream.iterate(
                        Optional.of(row),
                        Optional::isPresent,
                        current -> current.flatMap(PackRow::supersedes).map(now::get))
                .flatMap(Optional::stream)
                .reduce(row, (_, older) -> older)
                .entry()
                .id();
    }

    /** The newest open change stands in for a superseded winner; without one the winner is live again. */
    private void standIn(PackRow winner, Set<UUID> ancestors) {
        UUID root = root(winner);
        Optional<PackRow> open = next.values().stream()
                .filter(row -> live(row) && !id(row).equals(id(winner)) && !ancestors.contains(id(row)))
                .filter(row -> root(row).equals(root))
                .max(Comparator.comparing((PackRow row) -> row.entry().submittedAt()));
        if (open.isPresent()) {
            pointAt(open.get(), Optional.of(id(winner)));
        } else if (next.values().stream().noneMatch(row -> live(row) && sameStoredKey(row, winner))) {
            next.put(id(winner), restored(next.get(id(winner))));
        }
    }

    // The database allows one live entry per kind and key, and it compares the key as typed.
    private static boolean sameStoredKey(PackRow one, PackRow other) {
        return switch (one.entry()) {
            case PackEntry.Sound s ->
                other.entry() instanceof PackEntry.Sound o && s.symbol().equals(o.symbol());
            case PackEntry.Spelling s ->
                other.entry() instanceof PackEntry.Spelling o && s.letters().equals(o.letters());
        };
    }

    /** An entry the file no longer holds has left the pack, and nothing stands in for it. */
    private void dropUnheld() {
        List<PackRow> unheld = next.values().stream()
                .filter(row -> row.state().landed() && !holding.held().test(row.entry()))
                .filter(row -> !deferred.contains(id(row)) && !awaited(row))
                .toList();
        leftForLater |= unheld.stream().anyMatch(row -> stale(now.get(id(row))));
        unheld.stream().filter(row -> !stale(now.get(id(row)))).forEach(row -> {
            next.put(id(row), outOfPack(next.get(id(row)), false));
            repoint(row, Optional.empty());
        });
    }

    private boolean stale(PackRow row) {
        PackRow before = read.get(id(row));
        return before != null
                && (before.state().status() != row.state().status()
                        || before.state().oneSpeaker() != row.state().oneSpeaker()
                        || before.state().round() != row.state().round());
    }

    private void repoint(PackRow gone, Optional<UUID> to) {
        next.values().stream()
                .filter(row -> row.replaces().equals(Optional.of(id(gone))))
                .toList()
                .forEach(row -> pointAt(row, to.filter(winner -> !winner.equals(id(row)))));
    }

    private void pointAt(PackRow row, Optional<UUID> landed) {
        PackRow current = next.get(id(row));
        next.put(
                id(row),
                new PackRow(current.entry(), current.state(), landed, current.supersedes(), current.supersededFrom()));
    }

    private static PackRow landed(PackRow row) {
        PackEntryStatus status = row.state().status();
        PackRow in = new PackRow(row.entry(), row.state(), Optional.empty(), row.supersedes(), row.supersededFrom());
        return status == PackEntryStatus.SUPERSEDED
                ? with(in, row.state(), true, row.supersededFrom().map(PackSettlement::asLanded))
                : with(in, at(row.state(), asLanded(status)), true, Optional.empty());
    }

    private static PackRow outOfPack(PackRow row, boolean ancestor) {
        ReviewState state = row.state();
        if (state.status() == PackEntryStatus.SUPERSEDED) {
            return with(row, state, false, row.supersededFrom().map(status -> asUnlanded(status, state)));
        }
        PackEntryStatus kept = asUnlanded(state.status(), state);
        return ancestor && live(row)
                ? with(row, at(state, PackEntryStatus.SUPERSEDED), false, Optional.of(kept))
                : with(row, at(state, kept), false, Optional.empty());
    }

    private static PackRow restored(PackRow row) {
        PackEntryStatus status = row.supersededFrom().orElseThrow();
        return with(row, at(row.state(), status), true, Optional.empty());
    }

    private static PackEntryStatus asLanded(PackEntryStatus status) {
        return PackRows.confirmed(status) ? PackEntryStatus.LANDED : status;
    }

    private static PackEntryStatus asUnlanded(PackEntryStatus status, ReviewState state) {
        if (status != PackEntryStatus.LANDED) {
            return status;
        }
        return state.oneSpeaker() ? PackEntryStatus.ONE_SPEAKER : PackEntryStatus.APPROVED;
    }

    private static ReviewState at(ReviewState state, PackEntryStatus status) {
        return new ReviewState(status, state.overriddenBy(), state.round(), state.landed());
    }

    private static PackRow with(
            PackRow row, ReviewState state, boolean landed, Optional<PackEntryStatus> supersededFrom) {
        ReviewState next = new ReviewState(state.status(), state.overriddenBy(), state.round(), landed);
        return new PackRow(row.entry(), next, row.replaces(), row.supersedes(), supersededFrom);
    }

    private static boolean live(PackRow row) {
        return row.state().status().live();
    }

    private List<PackRow> changed() {
        List<PackRow> changed = new ArrayList<>(next.values().stream()
                .filter(row -> !row.equals(now.get(id(row))))
                .toList());
        changed.sort(Comparator.comparing(PackSettlement::live));
        return List.copyOf(changed);
    }
}
