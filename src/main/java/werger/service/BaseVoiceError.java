package werger.service;

import werger.ports.SynthesisError;

/** Why a base voice could not be listed, chosen or heard. */
public sealed interface BaseVoiceError {
    /** The rules that entries follow refused the call, or the language is unknown. */
    record Refused(EntryError error) implements BaseVoiceError {}

    record Speechless(SynthesisError error) implements BaseVoiceError {}

    /** The chosen key is not an installed voice. */
    record UnknownVoice() implements BaseVoiceError {}

    /** The language has no stored voice, or the stored one is not installed any more. */
    record NoBaseVoice() implements BaseVoiceError {}

    /**
     * The base voice cannot say a phoneme.
     *
     * @param quoted the phoneme as a quoted, escaped string
     */
    record UnknownPhoneme(String quoted) implements BaseVoiceError {}
}
