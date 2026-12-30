package werger.domain;

import java.text.Normalizer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** One Sound or Spelling of a language, as submitted for review. */
public sealed interface PackEntry {
    UUID id();

    String language();

    UUID submitter();

    Instant submittedAt();

    Optional<String> note();

    /** The stored form of every text of an entry but its note: NFC, then {@link String#strip}. */
    static String storedForm(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).strip();
    }

    /** A sound of the language, with an example word that contains it. */
    record Sound(
            UUID id,
            String language,
            UUID submitter,
            Instant submittedAt,
            Optional<String> note,
            String symbol,
            SoundClass soundClass,
            String exampleWord)
            implements PackEntry {
        public Sound {
            if (symbol.isBlank()) {
                throw new IllegalArgumentException("a sound needs a symbol");
            }
        }
    }

    /** How a group of letters is said, as a list of sound symbols, with a word that shows it. */
    record Spelling(
            UUID id,
            String language,
            UUID submitter,
            Instant submittedAt,
            Optional<String> note,
            String letters,
            List<String> sounds,
            String exampleWritten,
            List<String> exampleSaid)
            implements PackEntry {
        public Spelling {
            if (letters.isBlank()) {
                throw new IllegalArgumentException("a spelling needs letters");
            }
            sounds = List.copyOf(sounds);
            if (sounds.isEmpty() || sounds.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("a spelling needs at least one sound, none of them blank");
            }
            exampleSaid = List.copyOf(exampleSaid);
        }
    }
}
