package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import werger.ports.SignInRecords;

@SpringBootTest
class NoSignInProviderTest {
    @Autowired
    private SignInRecords records;

    // Never reset, so that the calls made at start are still recorded after another test ran.
    @MockitoBean(reset = MockReset.NONE)
    private JdbcTemplate jdbc;

    // The catch-up runs on its own thread, so the check watches it for one second; it cannot wait for its end.
    @Test
    void theCatchUpAtStartReadsNoDatabase() {
        verify(jdbc, after(1000).never()).queryForList(anyString(), eq(String.class));
    }

    @Test
    void unitContextsNeverReachSupabase() {
        assertThat(records).isInstanceOf(NoSignInProvider.class);
    }
}
