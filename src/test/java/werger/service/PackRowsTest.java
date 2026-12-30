package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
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

    private static PackRow approved(PackEntry entry) {
        return row(entry, PackEntryStatus.APPROVED, false, Optional.empty());
    }

    private static PackRow replacedAfterLanding(PackEntry entry) {
        return row(entry, PackEntryStatus.SUPERSEDED, true, Optional.of(PackEntryStatus.APPROVED));
    }

    private static PackRow replacing(PackEntry old, PackEntry change) {
        return new PackRow(
                change,
                new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false),
                Optional.of(old.id()),
                Optional.of(old.id()),
                Optional.empty());
    }

    private static PackEntry spellingSubmittedAt(String letters, String sound, String at) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                "zxx",
                UUID.randomUUID(),
                Instant.parse(at),
                Optional.empty(),
                letters,
                List.of(sound),
                letters,
                List.of(sound));
    }

    private static List<PackEntry> inPack(PackRow... rows) {
        return PackRows.inPack(List.of(rows)).stream().map(PackRow::entry).toList();
    }

    @Test
    void a_rejected_landed_entry_stays_out_after_it_is_replaced() {
        PackEntry old = spelling("x", "m");
        PackEntry replacement = spelling("x", "a");

        assertThat(inPack(
                        row(old, PackEntryStatus.SUPERSEDED, true, Optional.of(PackEntryStatus.REJECTED)),
                        row(replacement, PackEntryStatus.PENDING_REVIEW, false, Optional.empty())))
                .isEmpty();
    }

    @Test
    void a_pending_entry_does_not_displace_a_confirmed_one_of_the_same_key() {
        PackEntry a = vowel("a");
        PackEntry e = vowel("e");
        PackEntry approved = spelling("sh", "a");
        PackEntry reopened = spelling("Sh", "e");

        assertThat(inPack(
                        approved(a),
                        approved(e),
                        approved(approved),
                        row(reopened, PackEntryStatus.PENDING_REVIEW, true, Optional.empty())))
                .containsExactly(a, e, approved);
    }

    @Test
    void a_confirmed_entry_the_pack_cannot_take_does_not_displace_one_it_can() {
        PackEntry unusable = spelling("sh", "a");
        PackEntry reopened = spelling("Sh", "e");

        assertThat(inPack(
                        approved(vowel("e")),
                        approved(unusable),
                        row(reopened, PackEntryStatus.PENDING_REVIEW, true, Optional.empty())))
                .contains(reopened, unusable);
    }

    @Test
    void a_spelling_of_a_sound_that_stays_displaces_the_one_it_replaced() {
        PackEntry a = vowel("a");
        PackEntry old = spelling("x", "a");
        PackEntry change = spelling("y", "a");

        assertThat(inPack(
                        replacedAfterLanding(a),
                        replacedAfterLanding(old),
                        replacing(a, vowel("b".repeat(17))),
                        replacing(old, change)))
                .contains(a, change)
                .doesNotContain(old);
    }

    @Test
    void of_two_superseded_entries_with_one_key_the_one_submitted_last_stays() {
        PackEntry first = spellingSubmittedAt("q", "a", "2026-12-01T00:00:00Z");
        PackEntry last = spellingSubmittedAt("Q", "e", "2026-12-02T00:00:00Z");

        assertThat(inPack(
                        approved(vowel("a")),
                        approved(vowel("e")),
                        replacedAfterLanding(first),
                        replacedAfterLanding(last)))
                .contains(last)
                .doesNotContain(first);
    }

    @Test
    void a_live_spelling_takes_the_key_of_a_superseded_one_in_any_case() {
        PackEntry live = spelling("q", "a");
        PackEntry old = spelling("Q", "e");

        assertThat(inPack(approved(vowel("a")), approved(vowel("e")), approved(live), replacedAfterLanding(old)))
                .contains(live)
                .doesNotContain(old);
    }
}
