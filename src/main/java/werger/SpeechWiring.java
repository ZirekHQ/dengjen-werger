package werger;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.dengjen.DengjenBaseVoices;
import werger.adapters.dengjen.DengjenGrpcSynthesizer;
import werger.adapters.dengjen.EngineAuth;
import werger.ports.SpeechSynthesizer;
import werger.service.BaseVoiceService;
import werger.service.ListeningService;
import werger.service.PackEntryService;

/** Picks the concrete adapters that speak through the dengjen engine, for the services the HTTP layer calls. */
@Configuration
public class SpeechWiring {
    /**
     * The connection to the {@code dengjen-tts-grpc} server, which listens on loopback only, so it runs beside Werger.
     * Nothing connects until the first call.
     *
     * @param target the server's {@code host:port}
     * @param authToken the server's access token; empty when the server asks for none
     * @return the channel, shut down by Spring on exit
     */
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel dengjenChannel(
            @Value("${werger.speech.grpc-target}") String target,
            @Value("${werger.speech.auth-token}") String authToken) {
        return ManagedChannelBuilder.forTarget(target)
                .usePlaintext()
                .intercept(new EngineAuth(authToken))
                .build();
    }

    /**
     * The voice volunteers are correcting.
     *
     * @param channel the connection to the engine
     * @param voiceConfig the voice config path as the engine sees it; empty leaves speech unavailable
     * @param deadline how long one call may take
     * @return the synthesizer
     */
    @Bean
    SpeechSynthesizer speechSynthesizer(
            ManagedChannel channel,
            @Value("${werger.speech.voice-config}") String voiceConfig,
            @Value("${werger.speech.deadline}") Duration deadline) {
        return new DengjenGrpcSynthesizer(channel, voiceConfig, deadline);
    }

    /**
     * The installed voices that stand in for a language without one.
     *
     * @param channel the connection to the engine
     * @param voicesDir the engine's voice directory; empty leaves base voices unavailable
     * @param deadline how long one synthesis call may take, and how long the listing and the voice loads of one
     *     request may take together
     * @return the voices
     */
    @Bean
    DengjenBaseVoices dengjenBaseVoices(
            ManagedChannel channel,
            @Value("${werger.speech.voices-dir}") String voicesDir,
            @Value("${werger.speech.deadline}") Duration deadline) {
        return new DengjenBaseVoices(channel, voicesDir, deadline);
    }

    @Bean
    BaseVoiceService baseVoiceService(PackEntryRepo entries, PackEntryService packEntries, DengjenBaseVoices voices) {
        return new BaseVoiceService(entries, packEntries, voices, voices);
    }

    /**
     * The test sentences and their audio.
     *
     * @param synthesizer the engine
     * @return the service
     */
    @Bean
    ListeningService listeningService(SpeechSynthesizer synthesizer) {
        return new ListeningService(synthesizer);
    }
}
