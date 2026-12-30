package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;

class PackRowsTest {
    private static PackRow row(
            PackEntry entry, PackEntryStatus status, boolean landed, Optional<PackEntryStatus> supersededFrom) {
        return new PackRow(
                entry,
                new ReviewState(status, Optional.empty(), 1, landed),
                Optional.empty(),
                Optional.empty(),
                supersededFrom);
    }

    private static List<PackEntry> inPack(PackRow... rows) {
        return PackRows.inPack(List.of(rows)).stream().map(PackRow::entry).toList();
    }

    @Test
    void a_rejected_landed_entry_stays_out_after_it_is_replaced() {
        PackEntry old = PackEntries.spelling("x", "m");
        PackEntry replacement = PackEntries.spelling("x", "a");

        assertThat(inPack(
                        row(old, PackEntryStatus.SUPERSEDED, true, Optional.of(PackEntryStatus.REJECTED)),
                        row(replacement, PackEntryStatus.PENDING_REVIEW, false, Optional.empty())))
                .isEmpty();
    }

    @Test
    void a_pending_entry_does_not_displace_a_confirmed_one_of_the_same_key() {
        PackEntry approved = PackEntries.spelling("sh", "a");
        PackEntry reopened = PackEntries.spelling("Sh", "e");

        assertThat(inPack(
                        row(approved, PackEntryStatus.APPROVED, false, Optional.empty()),
                        row(reopened, PackEntryStatus.PENDING_REVIEW, true, Optional.empty())))
                .containsExactly(approved);
    }
}
