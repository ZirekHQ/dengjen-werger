package werger.service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import werger.domain.PackEntry;
import werger.domain.PackRow;

/** Which confirmed spellings a run leaves out because another entry has their line. */
final class LeftOut {
    private LeftOut() {}

    /**
     * Each left-out entry of {@code rows} with the one that has the line. {@code rendered} are the entries the run puts
     * in, {@code takes} says which spellings the pack can hold, {@code key} which of them cannot both go in, and
     * {@code line} what a spelling puts in the file.
     */
    static Map<UUID, UUID> of(
            List<PackRow> rows,
            List<? extends PackEntry> rendered,
            Predicate<PackEntry.Spelling> takes,
            Function<PackEntry.Spelling, String> key,
            Function<PackEntry.Spelling, String> line) {
        Map<String, List<PackRow>> byKey = rows.stream()
                .filter(row -> PackRows.confirmed(row.state().status()))
                .filter(row -> row.entry() instanceof PackEntry.Spelling spelling && takes.test(spelling))
                .collect(Collectors.groupingBy(row -> key.apply(spelling(row))));
        return byKey.values().stream()
                .flatMap(group -> group.stream()
                        .filter(row -> !row.state().landed())
                        .flatMap(row -> holder(group, rendered, line).stream()
                                // The holder's line is this entry's line too, so the file holds both.
                                .filter(holder -> !line.apply(spelling(holder)).equals(line.apply(spelling(row))))
                                .map(holder -> Map.entry(
                                        row.entry().id(), holder.entry().id()))))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** The rendered entry, or a landed one that already has its line. */
    private static Optional<PackRow> holder(
            List<PackRow> group, List<? extends PackEntry> rendered, Function<PackEntry.Spelling, String> line) {
        return group.stream()
                .filter(row -> rendered.contains(row.entry()))
                .findFirst()
                .map(chosen -> group.stream()
                        .filter(row -> row.state().landed()
                                && line.apply(spelling(row)).equals(line.apply(spelling(chosen))))
                        .findFirst()
                        .orElse(chosen));
    }

    private static PackEntry.Spelling spelling(PackRow row) {
        return (PackEntry.Spelling) row.entry();
    }
}
