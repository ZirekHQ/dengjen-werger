package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static werger.service.PackEntries.consonant;
import static werger.service.PackEntries.spelling;
import static werger.service.PackEntries.vowel;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;

/** The page's tests run eDeng's module on this file, so it must stay what the server renders. */
class VolunteerPageFixtureTest {

    @Test
    void theFixtureOfThePageTestsIsWhatPackFileRenders() throws IOException {
        List<EntryView> views = Stream.<PackEntry>of(
                        vowel("a"),
                        consonant("t"),
                        consonant("ʃ"),
                        spelling("a", "a"),
                        spelling("t", "t"),
                        spelling("ş", List.of("ʃ"), "şa", List.of("ʃ", "a")))
                .map(entry -> new EntryView(entry, PackEntryStatus.APPROVED))
                .toList();

        String rendered = PackFile.render(new Language("zza", "Zazaki"), views, List.of("my family"))
                .orElseThrow();

        try (var fixture = getClass().getResourceAsStream("/pack/volunteer-page.toml")) {
            assertThat(rendered).isEqualTo(new String(fixture.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
