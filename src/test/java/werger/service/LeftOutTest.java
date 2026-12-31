package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.spelling;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;

class LeftOutTest {
    private static PackRow row(PackEntry entry, PackEntryStatus status) {
        return new PackRow(
                entry,
                new ReviewState(status, Optional.empty(), 1, status == PackEntryStatus.LANDED),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
    }

    private static Map<UUID, UUID> leftOut(PackEntry rendered, PackRow... rows) {
        return LeftOut.of(
                List.of(rows),
                List.of(rendered),
                _ -> true,
                PackEntry.Spelling::letters,
                entry -> entry.letters() + entry.sounds());
    }

    @Test
    void a_confirmed_spelling_names_the_rendered_one_of_its_key() {
        PackEntry.Spelling out = spelling("k", "k");
        PackEntry.Spelling rendered = spelling("k", "q");

        assertThat(leftOut(rendered, row(out, PackEntryStatus.APPROVED), row(rendered, PackEntryStatus.APPROVED)))
                .containsExactly(Map.entry(out.id(), rendered.id()));
    }

    @Test
    void a_spelling_whose_line_the_holder_puts_in_is_not_left_out() {
        PackEntry.Spelling same = spelling("k", "k");
        PackEntry.Spelling rendered = spelling("c", "k");

        assertThat(LeftOut.of(
                        List.of(row(same, PackEntryStatus.APPROVED), row(rendered, PackEntryStatus.APPROVED)),
                        List.of(rendered),
                        _ -> true,
                        _ -> "one word",
                        _ -> "one line"))
                .isEmpty();
    }

    @Test
    void a_landed_spelling_that_a_new_line_takes_over_from_is_not_left_out() {
        PackEntry.Spelling landed = spelling("k", "k");
        PackEntry.Spelling rendered = spelling("k", "q");

        assertThat(leftOut(rendered, row(landed, PackEntryStatus.LANDED), row(rendered, PackEntryStatus.APPROVED)))
                .isEmpty();
    }
}
