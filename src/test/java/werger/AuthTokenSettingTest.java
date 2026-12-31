package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.grpc.Server;
import io.grpc.ServerBuilder;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import werger.ports.SpeechSynthesizer;

@ExtendWith(OutputCaptureExtension.class)
class AuthTokenSettingTest {
    // Read by its root path: the unit tests' own settings are under config/.
    @Test
    void theShippedSettingReadsTheEnginesVariableAndMayBeUnset() throws IOException {
        var shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));

        assertThat(shipped.getProperty("werger.speech.auth-token")).isEqualTo("${DENGJEN_GRPC_AUTH_TOKEN:}");
    }

    @Test
    void aServerWithAnInvalidTokenDoesNotStartAndNeverPrintsIt(CapturedOutput output) {
        Throwable failure = catchThrowable(() -> SpringApplication.run(
                        WergerApplication.class, "--server.port=0", "--werger.speech.auth-token=test token")
                .close());

        assertThat(failure)
                .as("the application started with an invalid DENGJEN_GRPC_AUTH_TOKEN")
                .isNotNull();
        assertThat(traceOf(failure))
                .contains("DENGJEN_GRPC_AUTH_TOKEN may hold only")
                .doesNotContain("test token");
        assertThat(output.getAll()).contains("DENGJEN_GRPC_AUTH_TOKEN").doesNotContain("test token");
    }

    @Test
    void debugLoggingDoesNotPrintTheToken(CapturedOutput output) throws IOException {
        List<String> sent = new CopyOnWriteArrayList<>();
        Server engine = standInEngine(sent);
        try (var _ = LogLevels.saved();
                var context = startAtDebug(engine.getPort())) {
            context.getBean(SpeechSynthesizer.class).speak("Silav");
        } finally {
            engine.shutdownNow();
        }

        assertThat(sent).containsExactly("Bearer test-token");
        assertThat(output.getAll()).contains("DEBUG").doesNotContain("Bearer test-token");
    }

    private static Server standInEngine(List<String> sent) throws IOException {
        return ServerBuilder.forPort(0)
                .addStreamTracerFactory(SpeechWiringTest.recorder(sent))
                .build()
                .start();
    }

    // The stand-in engine runs in this JVM. Its server logger stays at INFO, so the captured
    // output holds only Werger's client logs.
    private static ConfigurableApplicationContext startAtDebug(int enginePort) {
        return SpringApplication.run(
                WergerApplication.class,
                "--server.port=0",
                "--logging.level.root=DEBUG",
                "--logging.level.io.grpc=DEBUG",
                "--logging.level.io.grpc.netty.shaded.io.grpc.netty.NettyServerHandler=INFO",
                "--werger.speech.voice-config=/voices/kmr.onnx.json",
                "--werger.speech.grpc-target=localhost:" + enginePort,
                "--werger.speech.auth-token=test-token");
    }

    private static String traceOf(Throwable failure) {
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }
}
