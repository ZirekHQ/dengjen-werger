package werger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

class CreditTest {
    @Test
    void named_keeps_its_name() {
        assertThat(new Credit.Named("Baran Azad").name()).isEqualTo("Baran Azad");
    }

    @Test
    void alias_keeps_its_alias() {
        assertThat(new Credit.Alias("baran").alias()).isEqualTo("baran");
    }

    @Test
    void named_rejects_a_blank_name() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Credit.Named(" "));
    }

    @Test
    void alias_rejects_a_blank_alias() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Credit.Alias(" "));
    }
}
