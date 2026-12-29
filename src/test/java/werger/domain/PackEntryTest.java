package werger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PackEntryTest {
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    private static PackEntry.Sound sound(String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(), "kmr", UUID.randomUUID(), NOW, Optional.empty(), symbol, SoundClass.VOWEL, "av");
    }

    private static PackEntry.Spelling spelling(List<String> sounds, List<String> exampleSaid) {
        return spelling("a", sounds, exampleSaid);
    }

    private static PackEntry.Spelling spelling(String letters, List<String> sounds, List<String> exampleSaid) {
        return new PackEntry.Spelling(
                UUID.randomUUID(), "kmr", UUID.randomUUID(), NOW, Optional.empty(), letters, sounds, "av", exampleSaid);
    }

    @Test
    void spelling_rejects_blank_letters() {
        assertThatIllegalArgumentException().isThrownBy(() -> spelling(" ", List.of("a"), List.of("a")));
    }

    @Test
    void spelling_rejects_a_blank_sound() {
        assertThatIllegalArgumentException().isThrownBy(() -> spelling(List.of("a", " "), List.of("a")));
    }

    @Test
    void sound_rejects_a_blank_symbol() {
        assertThatIllegalArgumentException().isThrownBy(() -> sound(" "));
    }

    @Test
    void spelling_rejects_an_empty_sound_list() {
        assertThatIllegalArgumentException().isThrownBy(() -> spelling(List.of(), List.of("a")));
    }

    @Test
    void lists_are_copied() {
        List<String> sounds = new ArrayList<>(List.of("a"));
        List<String> exampleSaid = new ArrayList<>(List.of("a", "v"));
        PackEntry.Spelling entry = spelling(sounds, exampleSaid);

        sounds.add("e");
        exampleSaid.clear();

        assertThat(entry.sounds()).containsExactly("a");
        assertThat(entry.exampleSaid()).containsExactly("a", "v");
    }
}
