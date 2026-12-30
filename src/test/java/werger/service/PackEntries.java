package werger.service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import werger.domain.PackEntry;
import werger.domain.SoundClass;

/** Entries of one language, as the pack tests need them. */
final class PackEntries {
    private static final Instant SUBMITTED = Instant.parse("2026-12-29T12:00:00Z");

    private PackEntries() {}

    static PackEntry.Sound vowel(String symbol) {
        return sound(UUID.randomUUID(), symbol, SoundClass.VOWEL, "example of " + symbol);
    }

    static PackEntry.Sound consonant(String symbol) {
        return sound(UUID.randomUUID(), symbol, SoundClass.CONSONANT, "example of " + symbol);
    }

    static PackEntry.Sound sound(UUID submitter, String symbol, SoundClass soundClass, String exampleWord) {
        return new PackEntry.Sound(
                UUID.randomUUID(), "zxx", submitter, SUBMITTED, Optional.empty(), symbol, soundClass, exampleWord);
    }

    static PackEntry.Spelling spelling(String letters, List<String> sounds, String written, List<String> said) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                "zxx",
                UUID.randomUUID(),
                SUBMITTED,
                Optional.empty(),
                letters,
                sounds,
                written,
                said);
    }

    /** A spelling of one sound, shown by a word that is just its letters. */
    static PackEntry.Spelling spelling(String letters, String sound) {
        return spelling(letters, List.of(sound), letters, List.of(sound));
    }
}
