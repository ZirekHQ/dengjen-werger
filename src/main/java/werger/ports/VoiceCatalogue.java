package werger.ports;

import java.util.List;
import werger.domain.BaseVoice;

/** The voices installed beside the speech engine. */
public interface VoiceCatalogue {
    /**
     * The installed voices that list the sounds they accept.
     *
     * @return the voices, or why they cannot be listed
     */
    Result<SynthesisError, List<BaseVoice>> voices();
}
