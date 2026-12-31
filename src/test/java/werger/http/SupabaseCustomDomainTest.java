package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.test.web.servlet.MockMvc;
import werger.AppWiring;

@SpringBootTest(properties = "werger.auth.supabase-custom-domain=auth.example.org")
@AutoConfigureMockMvc
class SupabaseCustomDomainTest {
    private static final String PROJECT = "https://test-project.supabase.co";
    private static final String POLICY = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; "
            + "style-src 'self'; img-src 'self'; media-src blob:; "
            + "connect-src 'self' https://auth.example.org; base-uri 'none'; form-action 'none'; "
            + "frame-ancestors 'none'";

    @Autowired
    private MockMvc mvc;

    @Test
    void thePageAndItsPolicyNameTheCustomDomain() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content()
                        .string(containsString("<meta name=\"supabase-url\" content=\"https://auth.example.org\">")))
                .andExpect(content().string(not(containsString("supabase.co"))))
                .andExpect(header().string("Content-Security-Policy", POLICY));
    }

    // Read by its root path: the unit tests' own settings are under config/.
    @Test
    void theShippedSettingReadsTheVariableAndIsOptional() throws IOException {
        var shipped = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));

        assertThat(shipped.getProperty("werger.auth.supabase-custom-domain")).isEqualTo("${SUPABASE_CUSTOM_DOMAIN:}");
    }

    // Supabase Auth keeps its issuer on the project domain, and the secret key must not follow a second setting.
    @Test
    void theServersOwnCallsAndTheIssuerNeverReadTheCustomDomain() {
        assertThat(settingsOf(SupabaseAuth.class, "jwtDecoder")).containsExactly("${werger.auth.supabase-url}");
        assertThat(settingsOf(AppWiring.class, "signInRecords"))
                .containsExactly("${werger.auth.supabase-url}", "${werger.auth.supabase-secret-key}");
    }

    private static List<String> settingsOf(Class<?> type, String name) {
        Method bean = Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(name))
                .findFirst()
                .orElseThrow();
        return Arrays.stream(bean.getParameters())
                .map(parameter -> parameter.getAnnotation(Value.class).value())
                .toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\n"})
    void aBlankCustomDomainLeavesTheProjectAddress(String blank) {
        assertThat(SupabaseAuth.pageUrl(PROJECT + "/", blank)).isEqualTo(PROJECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"auth.example.org", "a-1.b.example.co.uk", "example.org", "notsupabase.co", "a.xn--p1ai"})
    void anExactHostNameBecomesAnHttpsAddress(String host) {
        assertThat(SupabaseAuth.pageUrl(PROJECT, host)).isEqualTo("https://" + host);
    }

    @ParameterizedTest
    @MethodSource("refused")
    void anythingElseIsRefused(String value) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> SupabaseAuth.pageUrl(PROJECT, value))
                .withMessageContaining("werger.auth.supabase-custom-domain");
    }

    static Stream<String> refused() {
        return Stream.of(
                "https://auth.example.org",
                "http://auth.example.org",
                "//auth.example.org",
                "auth.example.org:443",
                "auth.example.org/",
                "auth.example.org/path",
                "user@auth.example.org",
                "auth.example.org?a=1",
                "auth.example.org#a",
                "*.example.org",
                "192.168.0.1",
                "1.2.3.0x4",
                "[::1]",
                "localhost",
                "auth.localhost",
                "auth",
                "auth..example.org",
                ".example.org",
                "auth.example.org.",
                "-auth.example.org",
                "auth-.example.org",
                "Auth.example.org",
                "auth_1.example.org",
                "auth.exämple.org",
                " auth.example.org",
                "auth.example.org ",
                "auth.example .org",
                "auth.example.org\n",
                "auth.example.org\nevil.org",
                "auth.example.org; script-src *",
                "auth.example.org'",
                "auth.example.org\"><script>",
                "abcd.supabase.co",
                "a.b.supabase.co",
                "supabase.co",
                "a".repeat(64) + ".example.org",
                ("a".repeat(63) + ".").repeat(4) + "org");
    }

    @Test
    void theProjectAddressIsStillRequiredAndChecked() {
        for (String url : List.of("", "https://auth.example.org")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> SupabaseAuth.pageUrl(url, "auth.example.org"))
                    .withMessageContaining("werger.auth.supabase-url");
        }
    }

    @Test
    void thePageRefusesABadCustomDomain() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new PageController(PROJECT, "localhost", "key"))
                .withMessageContaining("werger.auth.supabase-custom-domain");
    }
}
