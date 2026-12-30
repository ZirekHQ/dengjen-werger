package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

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

        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString())
                .contains("DENGJEN_GRPC_AUTH_TOKEN may hold only")
                .doesNotContain("test token");
        assertThat(output.getAll()).contains("DENGJEN_GRPC_AUTH_TOKEN").doesNotContain("test token");
    }
}
