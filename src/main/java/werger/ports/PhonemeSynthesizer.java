package werger.ports;

import java.util.List;
import werger.domain.Speech;

/** Speaks phonemes in an installed voice, without reading any text. */
public interface PhonemeSynthesizer {
    /**
     * Speaks one utterance.
     *
     * @param voiceKey the key the voice is installed under
     * @param phonemes symbols of the voice's sound set, with a single space between words
     * @return the audio, or why there is none
     */
    Result<SynthesisError, Speech> speak(String voiceKey, List<String> phonemes);
}
