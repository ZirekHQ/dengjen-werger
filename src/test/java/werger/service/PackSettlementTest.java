package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.SoundClass;

class PackSettlementTest {
    private static PackEntry vowelAfter(int minutes) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                "zxx",
                UUID.randomUUID(),
                Instant.EPOCH.plusSeconds(60L * minutes),
                Optional.empty(),
                "a",
                SoundClass.VOWEL,
                "example of a");
    }

    private static PackRow row(PackEntry entry, PackEntryStatus status, boolean landed) {
        return row(entry, new ReviewState(status, Optional.empty(), 1, landed));
    }

    private static PackRow row(PackEntry entry, ReviewState state) {
        return new PackRow(entry, state, Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static PackRow superseded(PackEntry entry, PackEntryStatus from, boolean landed) {
        PackRow row = row(entry, PackEntryStatus.SUPERSEDED, landed);
        return new PackRow(entry, row.state(), Optional.empty(), Optional.empty(), Optional.of(from));
    }

    private static PackRow replacing(PackRow old, PackRow row) {
        return new PackRow(
                row.entry(),
                row.state(),
                row.replaces(),
                Optional.of(old.entry().id()),
                row.supersededFrom());
    }

    private static Predicate<PackEntry> file(PackRow... named) {
        List<UUID> ids = Arrays.stream(named).map(row -> row.entry().id()).toList();
        return entry -> ids.contains(entry.id());
    }

    private static List<PackRow> changes(List<PackRow> rows, Predicate<PackEntry> file) {
        return changes(rows, rows, file);
    }

    private static List<PackRow> changes(List<PackRow> read, List<PackRow> now, Predicate<PackEntry> file) {
        return PackSettlement.settled(read, now, PackSettlement.Holding.naming(file))
                .changes();
    }

    private static PackRow of(List<PackRow> changes, PackRow row) {
        return changes.stream()
                .filter(changed -> changed.entry().id().equals(row.entry().id()))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void of_a_chain_the_newest_entry_the_file_names_lands_and_the_newest_change_stands_for_it() {
        PackRow a = superseded(vowelAfter(0), PackEntryStatus.APPROVED, false);
        PackRow b = replacing(a, superseded(vowelAfter(1), PackEntryStatus.APPROVED, false));
        PackRow c = replacing(b, row(vowelAfter(2), PackEntryStatus.PENDING_REVIEW, false));

        List<PackRow> changes = changes(List.of(a, b, c), file(a, b));

        assertThat(of(changes, b).state().landed()).isTrue();
        assertThat(of(changes, b).supersededFrom()).contains(PackEntryStatus.LANDED);
        assertThat(of(changes, c).replaces()).contains(b.entry().id());
        assertThat(changes).hasSize(2);
    }

    @Test
    void a_very_long_chain_of_changes_is_settled() {
        List<PackRow> rows = new ArrayList<>();
        rows.add(superseded(vowelAfter(0), PackEntryStatus.APPROVED, false));
        for (int minute = 1; minute < 20_000; minute++) {
            rows.add(replacing(rows.getLast(), superseded(vowelAfter(minute), PackEntryStatus.APPROVED, false)));
        }
        PackRow named = rows.getLast();
        PackRow open = replacing(named, row(vowelAfter(20_000), PackEntryStatus.PENDING_REVIEW, false));
        rows.add(open);

        assertThat(of(changes(rows, file(named)), open).replaces())
                .contains(named.entry().id());
    }

    @Test
    void an_entry_whose_stand_in_changed_during_the_run_is_left_for_a_later_one() {
        PackRow old = superseded(vowel("a"), PackEntryStatus.LANDED, true);
        PackRow read = replacing(old, row(vowel("e"), PackEntryStatus.APPROVED, false));
        PackRow now = replacing(old, superseded(read.entry(), PackEntryStatus.APPROVED, false));

        PackRow newer = replacing(now, row(vowel("i"), PackEntryStatus.PENDING_REVIEW, false));

        assertThat(changes(List.of(read), List.of(old, now, newer), file(now))).isEmpty();
    }

    @Test
    void a_settlement_says_whether_it_left_anything_for_a_later_run() {
        PackRow read = row(vowel("a"), PackEntryStatus.APPROVED, false);
        PackRow reviewed =
                row(read.entry(), new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 2, false));
        PackRow gone = row(vowel("e"), PackEntryStatus.APPROVED, true);
        PackRow reopened = row(gone.entry(), PackEntryStatus.PENDING_REVIEW, true);

        assertThat(complete(read, read, file(read))).isTrue();
        assertThat(complete(read, reviewed, entry -> true)).isFalse();
        assertThat(complete(gone, gone, entry -> false)).isTrue();
        assertThat(complete(gone, reopened, entry -> false)).isFalse();
    }

    private static boolean complete(PackRow read, PackRow now, Predicate<PackEntry> file) {
        var holding = new PackSettlement.Holding(file, PackRows.Key::of, PackSettlement.PREFERENCE, _ -> false);
        return PackSettlement.settled(List.of(read), List.of(now), holding).complete();
    }

    @Test
    void a_live_entry_is_preferred_to_a_replaced_one_the_file_names_too() {
        PackRow a = superseded(vowel("a"), PackEntryStatus.APPROVED, false);
        PackRow b = replacing(a, row(vowel("a"), PackEntryStatus.APPROVED, false));

        List<PackRow> changes = changes(List.of(a, b), file(a, b));

        assertThat(changes).hasSize(1);
        assertThat(of(changes, b).state().status()).isEqualTo(PackEntryStatus.LANDED);
    }

    @Test
    void an_entry_withdrawn_before_it_was_seen_to_land_stays_out() {
        PackRow a = superseded(vowel("a"), PackEntryStatus.APPROVED, false);

        assertThat(changes(List.of(a), file(a))).isEmpty();
    }

    @Test
    void the_replaced_entry_is_restored_only_while_its_key_is_free() {
        PackRow a = superseded(vowel("a"), PackEntryStatus.APPROVED, false);
        PackRow b = replacing(a, superseded(vowel("e"), PackEntryStatus.PENDING_REVIEW, false));
        PackRow holder = row(vowel("a"), PackEntryStatus.PENDING_REVIEW, false);

        List<PackRow> changes = changes(List.of(a, b, holder), file(a));

        assertThat(of(changes, a).state().status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(of(changes, a).state().landed()).isTrue();
    }

    @Test
    void a_landed_spelling_that_differs_in_case_only_is_no_longer_landed() {
        PackRow upper = row(spelling("X", "a"), PackEntryStatus.LANDED, true);
        PackRow lower = row(spelling("x", "e"), PackEntryStatus.APPROVED, false);

        List<PackRow> changes = changes(List.of(upper, lower), file(lower));

        assertThat(of(changes, upper).state().status()).isEqualTo(PackEntryStatus.APPROVED);
        assertThat(of(changes, upper).state().landed()).isFalse();
        assertThat(of(changes, lower).state().landed()).isTrue();
    }

    @Test
    void a_rejected_entry_the_file_has_dropped_is_no_longer_landed() {
        PackRow a = row(vowel("a"), PackEntryStatus.REJECTED, true);

        assertThat(of(changes(List.of(a), file()), a).state().landed()).isFalse();
    }

    @Test
    void a_confirmed_entry_the_file_has_lost_is_no_longer_landed() {
        PackRow a = row(vowel("a"), PackEntryStatus.LANDED, true);

        PackRow changed = of(changes(List.of(a), file()), a);

        assertThat(changed.state().status()).isEqualTo(PackEntryStatus.APPROVED);
        assertThat(changed.state().landed()).isFalse();
    }

    @Test
    void a_reopened_entry_the_file_has_lost_waits_on_without_being_landed() {
        PackRow a = row(vowel("a"), new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 2, true));

        PackRow changed = of(changes(List.of(a), file()), a);

        assertThat(changed.state().status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(changed.state().landed()).isFalse();
    }

    @Test
    void a_replaced_entry_the_file_has_lost_has_no_stand_in() {
        PackRow a = superseded(vowel("a"), PackEntryStatus.LANDED, true);
        PackRow pending = replacing(a, row(vowel("a"), PackEntryStatus.PENDING_REVIEW, false));
        PackRow b = new PackRow(
                pending.entry(), pending.state(), Optional.of(a.entry().id()), pending.supersedes(), Optional.empty());

        List<PackRow> changes = changes(List.of(a, b), file());

        assertThat(of(changes, a).state().landed()).isFalse();
        assertThat(of(changes, a).supersededFrom()).contains(PackEntryStatus.APPROVED);
        assertThat(of(changes, b).replaces()).isEmpty();
    }

    @Test
    void nothing_of_a_key_is_settled_when_the_entry_to_take_out_changed_since_it_was_read() {
        PackRow a = superseded(vowel("a"), PackEntryStatus.APPROVED, true);
        PackRow b = replacing(a, superseded(vowel("a"), PackEntryStatus.APPROVED, false));
        PackRow restored = row(a.entry(), PackEntryStatus.LANDED, true);

        assertThat(changes(List.of(a, b), List.of(restored, b), file(b))).isEmpty();
    }
}
