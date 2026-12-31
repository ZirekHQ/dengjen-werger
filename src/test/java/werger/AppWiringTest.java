package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;
import werger.adapters.supabase.SupabaseAdmin;

class AppWiringTest {
    private static final String PROJECT = "https://abcd.supabase.co";

    // Every Spring context in the tests replaces this bean, so only a direct call reaches it.
    @Test
    void theServerDeletesSignInRecordsThroughSupabase() {
        assertThat(new AppWiring().signInRecords(PROJECT, "sb_secret_x")).isInstanceOf(SupabaseAdmin.class);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AppWiring().signInRecords(PROJECT, " "))
                .withMessageContaining("supabase-secret-key");
    }
}
