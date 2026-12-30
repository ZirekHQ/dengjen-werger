package werger.domain;

import java.util.List;

/** What a word file cannot hold, told apart by its content and not by the entry that has it. */
public sealed interface HandRule {
    /** A letter rule. */
    record Letters(String letters, List<String> sounds) implements HandRule {}

    /** A sound and its class. */
    record Phoneme(String symbol, SoundClass soundClass) implements HandRule {}

    /** The rule that {@code entry} asks for. */
    static HandRule of(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Spelling spelling -> new Letters(spelling.letters(), spelling.sounds());
            case PackEntry.Sound sound -> new Phoneme(sound.symbol(), sound.soundClass());
        };
    }
}
