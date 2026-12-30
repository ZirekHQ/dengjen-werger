package werger;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import werger.ports.SignInRecords;

@SpringBootTest
class NoSignInProviderTest {
    @Autowired
    private SignInRecords records;

    @Test
    void unitContextsNeverReachSupabase() {
        assertThat(records).isInstanceOf(NoSignInProvider.class);
    }
}
