package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class PageControllerTest {
    @Test
    void aSettingCannotBreakOutOfItsAttribute() throws IOException {
        String page = new PageController("https://abcd.supabase.co", "a\"><script>").page();

        assertThat(page).contains("content=\"a&quot;&gt;&lt;script&gt;\">").doesNotContain("a\"><script>");
    }

    @Test
    void anAddressThatIsNotASupabaseProjectNeverReachesThePage() {
        assertThatThrownBy(() -> new PageController("https://example.org", "key"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
