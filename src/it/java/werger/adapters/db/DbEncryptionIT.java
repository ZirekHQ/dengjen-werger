package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DbEncryptionIT {
    private static boolean hasCredentials() {
        return List.of("DB_HOST", "DB_USER", "DB_PASSWORD", "DB_NAME").stream().allMatch(name -> {
            String value = System.getenv(name);
            return value != null && !value.isEmpty();
        });
    }

    // The connection fails before pgJDBC reads the certificate file, so the file does not have to exist.
    private static DbConfig withTheFullCheck() {
        DbConfig env = DbConfig.fromEnv(name -> Optional.ofNullable(System.getenv(name)));
        return new DbConfig(
                env.host(),
                env.port(),
                env.user(),
                env.password(),
                env.database(),
                new DbConfig.Encryption.VerifyFull("unread.crt"));
    }

    @Test
    void theFullCheckRefusesAServerWithoutEncryptionAndDoesNotFallBack() {
        assumeTrue(hasCredentials(), "set DB_HOST, DB_PORT, DB_USER, DB_PASSWORD, DB_NAME to run against Postgres");
        assumeTrue("off".equals(System.getenv("DB_SSL")), "needs a Postgres without encryption: set DB_SSL=off");
        DbConfig config = withTheFullCheck();
        assertThatExceptionOfType(SQLException.class)
                .isThrownBy(() -> DriverManager.getConnection(config.jdbcUrl(), config.user(), config.password())
                        .close())
                .withMessageContaining("The server does not support SSL");
    }
}
