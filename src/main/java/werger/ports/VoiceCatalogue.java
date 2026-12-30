package werger.ports;

import java.util.List;
import java.util.Optional;
import werger.domain.BaseVoice;

/** The voices installed beside the speech engine. */
public interface VoiceCatalogue {
    /**
     * The installed voices that list the sounds they accept.
     *
     * @return the voices, or why they cannot be listed
     */
    Result<SynthesisError, List<BaseVoice>> voices();

    /**
     * One installed voice, asked for without depending on any other.
     *
     * @param key the key the voice is installed under
     * @return the voice, empty when it is not among {@link #voices}, or why it cannot be asked for
     */
    Result<SynthesisError, Optional<BaseVoice>> voice(String key);
}
