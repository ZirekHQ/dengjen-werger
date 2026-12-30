package werger;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;

class SecretKeySettingTest {
    private static void start(String secretKey) {
        SpringApplication.run(
                        WergerApplication.class, "--server.port=0", "--werger.auth.supabase-secret-key=" + secretKey)
                .close();
    }

    @Test
    void aServerWithoutTheSecretKeyDoesNotStart() {
        assertThatThrownBy(() -> start("${WERGER_UNSET_SETTING}")).hasStackTraceContaining("WERGER_UNSET_SETTING");
    }

    @Test
    void aServerWithABlankSecretKeyDoesNotStart() {
        assertThatThrownBy(() -> start(" ")).hasStackTraceContaining("supabase-secret-key is blank");
    }
}
