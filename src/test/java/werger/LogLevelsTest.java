package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class LogLevelsTest {
    private final Logger set = logger("werger.LogLevelsTest.set");
    private final Logger inherited = logger("werger.LogLevelsTest.inherited");

    @BeforeEach
    void start() {
        set.setLevel(Level.WARN);
    }

    @AfterEach
    void stop() {
        set.setLevel(null);
        inherited.setLevel(null);
    }

    @Test
    void closingSetsTheLevelsBack() {
        try (var _ = LogLevels.saved()) {
            raise();
        }

        assertRestored();
    }

    @Test
    void closingSetsTheLevelsBackAfterAFailure() {
        assertThatThrownBy(() -> {
                    try (var _ = LogLevels.saved()) {
                        raise();
                        throw new IllegalStateException("broken");
                    }
                })
                .hasMessage("broken");

        assertRestored();
    }

    private void raise() {
        set.setLevel(Level.DEBUG);
        inherited.setLevel(Level.DEBUG);
    }

    private void assertRestored() {
        assertThat(set.getLevel()).isEqualTo(Level.WARN);
        assertThat(inherited.getLevel()).isNull();
    }

    private static Logger logger(String name) {
        return (Logger) LoggerFactory.getLogger(name);
    }
}
