package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class DbConfigTest {
    private static final Map<String, String> ALL_PRESENT = Map.of(
            "DB_HOST", "localhost",
            "DB_PORT", "5432",
            "DB_USER", "user",
            "DB_PASSWORD", "pass",
            "DB_NAME", "db",
            "DB_SSL", "off");

    private static DbConfig fromMap(Map<String, String> env) {
        return DbConfig.fromEnv(name -> Optional.ofNullable(env.get(name)));
    }

    private static Map<String, String> with(String key, String value) {
        Map<String, String> env = new HashMap<>(ALL_PRESENT);
        if (value == null) {
            env.remove(key);
        } else {
            env.put(key, value);
        }
        return env;
    }

    @Test
    void fromEnvFailsWithNoSuchElementWhenARequiredVarIsMissing() {
        assertThatExceptionOfType(NoSuchElementException.class).isThrownBy(() -> fromMap(Map.of()));
    }

    @Test
    void fromEnvSucceedsAndParsesAllFieldsWhenEveryVarIsPresent() {
        assertThat(fromMap(ALL_PRESENT))
                .isEqualTo(new DbConfig("localhost", 5432, "user", "pass", "db", new DbConfig.Encryption.Off()));
    }

    @Test
    void aConfigWithEncryptionOffForARemoteHostCannotBeBuilt() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() ->
                        new DbConfig("db.example.org", 5432, "user", "pass", "db", new DbConfig.Encryption.Off()));
    }

    @Test
    void theFullCheckCannotBeBuiltWithoutARootCertificate() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new DbConfig.Encryption.VerifyFull(" "));
    }

    @Test
    void fromEnvDefaultsDbPortTo6543WhenUnset() {
        assertThat(fromMap(with("DB_PORT", null)).port()).isEqualTo(6543);
    }

    @Test
    void fromEnvFailsOnANonNumericDbPort() {
        assertThatExceptionOfType(NumberFormatException.class)
                .isThrownBy(() -> fromMap(with("DB_PORT", "not-a-number")));
    }

    @Test
    void jdbcUrlDisablesServerSidePreparedStatementsForSupavisor() {
        assertThat(fromMap(ALL_PRESENT).jdbcUrl())
                .isEqualTo("jdbc:postgresql://localhost:5432/db?prepareThreshold=0&sslmode=disable");
    }

    private static Map<String, String> fullCheck(String host, String rootCert) {
        Map<String, String> env = with("DB_SSL", null);
        env.put("DB_HOST", host);
        if (rootCert != null) {
            env.put("DB_SSL_ROOT_CERT", rootCert);
        }
        return env;
    }

    private static Map<String, String> encryptionOff(String host) {
        Map<String, String> env = with("DB_SSL", "off");
        env.put("DB_HOST", host);
        return env;
    }

    private static DbConfig verifyFull(String host, String rootCert) {
        return new DbConfig(host, 5432, "user", "pass", "db", new DbConfig.Encryption.VerifyFull(rootCert));
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.example.org", "aws-0-eu-central-1.pooler.example.com", "db_1", "10.0.0.1", "localhost"})
    void jdbcUrlChecksCertificateAndHostNameByDefault(String host) {
        assertThat(verifyFull(host, "/etc/ca.crt").jdbcUrl())
                .isEqualTo("jdbc:postgresql://" + host + ":5432/db?prepareThreshold=0"
                        + "&sslmode=verify-full&sslrootcert=%2Fetc%2Fca.crt");
    }

    @Test
    void jdbcUrlEncodesTheRootCertificatePath() {
        assertThat(verifyFull("db.example.org", "/a b/c&d+e.crt").jdbcUrl())
                .endsWith("&sslrootcert=%2Fa+b%2Fc%26d%2Be.crt");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "db.example.org/db?sslfactory=org.postgresql.ssl.NonValidatingFactory&x=",
                "db.example.org/db",
                "db.example.org?x",
                "db.example.org=x",
                "[db.example.org",
                "db.example.org]",
                "db.example.org#x",
                "db.example.org&x",
                "db.example.org%2Fdb",
                "db.example.org:5432",
                "db.example.org,other.example.org",
                "db.example.org ",
                "db.example.org\n",
                "::1",
                "[::1]",
                " ",
                ""
            })
    void theFullCheckRefusesAHostThatIsNotOneHostName(String host) {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> verifyFull(host, "/etc/ca.crt"))
                .withMessageContaining("DB_HOST must be one host name");
    }

    @Test
    void fromEnvUsesTheFullCheckWhenTheRootCertificateCanBeRead(@TempDir Path folder) throws IOException {
        String rootCert = Files.createFile(folder.resolve("ca.crt")).toString();
        assertThat(fromMap(fullCheck("db.example.org", rootCert))).isEqualTo(verifyFull("db.example.org", rootCert));
    }

    @Test
    void fromEnvRefusesARootCertificateThatIsNotAReadableFile(@TempDir Path folder) {
        for (Path notAFile : List.of(folder, folder.resolve("missing.crt"))) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .isThrownBy(() -> fromMap(fullCheck("db.example.org", notAFile.toString())))
                    .withMessageContaining("DB_SSL_ROOT_CERT")
                    .withMessageContaining(notAFile.toString());
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void fromEnvNamesTheRootCertificateSettingWhenItIsMissingOrBlank(String rootCert) {
        assertThatExceptionOfType(NoSuchElementException.class)
                .isThrownBy(() -> fromMap(fullCheck("localhost", rootCert)))
                .withMessageContaining("DB_SSL_ROOT_CERT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1", "127.255.0.9", "::1", "[::1]"})
    void encryptionCanBeTurnedOffForThisMachine(String host) {
        assertThat(fromMap(encryptionOff(host)).jdbcUrl()).endsWith("?prepareThreshold=0&sslmode=disable");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "db.example.org",
                "localhost,db.example.org",
                "localhost.example.org",
                "127.0.0.1.example.org",
                "127.0.0.1,db.example.org",
                "127.1",
                "127.0.0.256",
                "127.0.0.01",
                "128.0.0.1",
                "10.0.0.1",
                "0.0.0.0",
                "::2",
                "[::1",
                "LOCALHOST",
                "localhost ",
                ""
            })
    void fromEnvRefusesToTurnEncryptionOffForAnyOtherHost(String host) {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> fromMap(encryptionOff(host)))
                .withMessageContaining("DB_SSL=off is allowed only when DB_HOST is this machine");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "OFF", "Off", "false", "off ", "disable", "verify-full"})
    void fromEnvRefusesAnyOtherValueOfDbSsl(String value) {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> fromMap(with("DB_SSL", value)))
                .withMessageContaining("The only value of DB_SSL is \"off\"");
    }

    @Test
    void neitherTheConfigNorAStartErrorPrintsThePassword() {
        Map<String, String> env = encryptionOff("db.example.org");
        env.put("DB_PASSWORD", "hunter2");
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> fromMap(env))
                .satisfies(error -> assertThat(error.getMessage()).doesNotContain("hunter2"));
        env.put("DB_HOST", "localhost");
        assertThat(fromMap(env).toString()).contains("localhost").doesNotContain("hunter2");
    }

    @Test
    void jdbcUrlBracketsAnIpv6HostAndEncodesTheDatabaseName() {
        DbConfig config = new DbConfig("::1", 5432, "user", "pass", "my?db", new DbConfig.Encryption.Off());
        assertThat(config.jdbcUrl())
                .isEqualTo("jdbc:postgresql://[::1]:5432/my%3Fdb?prepareThreshold=0&sslmode=disable");
    }
}
