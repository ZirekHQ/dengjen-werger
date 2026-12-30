package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

class SecretKeySettingTest {
    private static void start(String secretKey) {
        SpringApplication.run(
                        WergerApplication.class, "--server.port=0", "--werger.auth.supabase-secret-key=" + secretKey)
                .close();
    }

    // Read by its root path: the unit tests' own settings are under config/.
    @Test
    void theShippedSecretKeySettingHasNoDefault() throws IOException {
        var shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));

        assertThat(shipped.getProperty("werger.auth.supabase-secret-key")).isEqualTo("${SUPABASE_SECRET_KEY}");
    }

    @Test
    void aSecretKeyPlaceholderThatStaysUnresolvedStopsTheServer() {
        assertThatThrownBy(() -> start("${WERGER_UNSET_SETTING}")).hasStackTraceContaining("WERGER_UNSET_SETTING");
    }

    @Test
    void aServerWithABlankSecretKeyDoesNotStart() {
        assertThatThrownBy(() -> start(" ")).hasStackTraceContaining("supabase-secret-key is blank");
    }
}
