package werger.adapters.db;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

public record DbConfig(String host, int port, String user, String password, String database, Encryption encryption) {
    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern LOOPBACK_IPV4 = Pattern.compile("127(\\." + OCTET + "){3}");

    /** How the connection to the database server is protected. */
    public sealed interface Encryption {
        /**
         * Encrypted, with the server's certificate and host name checked.
         *
         * @param rootCert the file of the certificate authority that signs the server's certificate
         */
        record VerifyFull(String rootCert) implements Encryption {
            public VerifyFull {
                if (rootCert.isBlank()) {
                    throw new IllegalArgumentException("The root certificate file must not be blank");
                }
            }
        }

        /** No encryption, which {@link DbConfig} accepts only for a database on this machine. */
        record Off() implements Encryption {}
    }

    public DbConfig {
        switch (encryption) {
            case Encryption.VerifyFull _ -> requireHostName(host);
            case Encryption.Off() -> requireThisMachine(host);
        }
    }

    // The host goes into the JDBC URL as it is: "/" or "?" in it could add parameters that turn the check off.
    private static void requireHostName(String host) {
        if (!HOST_NAME.matcher(host).matches()) {
            throw new IllegalArgumentException("DB_HOST must be one host name, as the server's certificate states it: "
                    + "only letters, digits, \".\", \"-\" and \"_\", and no port, list or IPv6 address");
        }
    }

    private static void requireThisMachine(String host) {
        if (!isThisMachine(host)) {
            throw new IllegalArgumentException("DB_SSL=off is allowed only when DB_HOST is this machine (localhost, "
                    + "127.0.0.0/8 or ::1): anyone on the network path to another host could read and change the data");
        }
    }

    // Names are not resolved: what a name resolves to can change after this check.
    private static boolean isThisMachine(String host) {
        return switch (host) {
            case "localhost", "::1", "[::1]" -> true;
            default -> LOOPBACK_IPV4.matcher(host).matches();
        };
    }

    private static String required(Function<String, Optional<String>> lookup, String name) {
        return lookup.apply(name).orElseThrow(() -> missing(name));
    }

    private static NoSuchElementException missing(String name) {
        return new NoSuchElementException("Missing required env var: " + name);
    }

    /** Reads connection settings through {@code lookup} so tests never have to touch the real environment. */
    public static DbConfig fromEnv(Function<String, Optional<String>> lookup) {
        return new DbConfig(
                required(lookup, "DB_HOST"),
                Integer.parseInt(lookup.apply("DB_PORT").orElse("6543")),
                required(lookup, "DB_USER"),
                required(lookup, "DB_PASSWORD"),
                required(lookup, "DB_NAME"),
                encryption(lookup));
    }

    private static Encryption encryption(Function<String, Optional<String>> lookup) {
        Optional<String> mode = lookup.apply("DB_SSL");
        if (mode.isEmpty()) {
            return new Encryption.VerifyFull(readableRootCert(lookup));
        }
        if (!mode.get().equals("off")) {
            throw new IllegalArgumentException(
                    "The only value of DB_SSL is \"off\"; leave it unset for an encrypted and checked connection");
        }
        return new Encryption.Off();
    }

    // The pool connects lazily, so without this check a wrong path would fail every database call, not the start.
    private static String readableRootCert(Function<String, Optional<String>> lookup) {
        String rootCert = lookup.apply("DB_SSL_ROOT_CERT")
                .filter(file -> !file.isBlank())
                .orElseThrow(() -> missing("DB_SSL_ROOT_CERT"));
        Path file = Path.of(rootCert);
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IllegalArgumentException("DB_SSL_ROOT_CERT is not a readable file: " + rootCert);
        }
        return rootCert;
    }

    /**
     * {@code prepareThreshold=0} stops pgjdbc from ever promoting a statement to a named server-side prepared
     * statement. Supavisor's transaction pooler (port 6543) hands out a backend connection per transaction, not per
     * session, so a named statement prepared on one backend can be missing or collide on the next.
     */
    public String jdbcUrl() {
        // An IPv6 literal needs brackets to be parsed as a host, and pgJDBC URL-decodes parameters and names.
        String urlHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return "jdbc:postgresql://" + urlHost + ":" + port + "/" + encode(database) + "?prepareThreshold=0"
                + encryptionParameters();
    }

    private String encryptionParameters() {
        return switch (encryption) {
            case Encryption.VerifyFull(String rootCert) -> "&sslmode=verify-full&sslrootcert=" + encode(rootCert);
            case Encryption.Off() -> "&sslmode=disable";
        };
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "DbConfig[host=" + host + ", port=" + port + ", user=" + user + ", database=" + database
                + ", encryption=" + encryption + "]";
    }
}
