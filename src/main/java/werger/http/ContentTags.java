package werger.http;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.core.io.Resource;

/** Entity tags made from the content of files that do not change while the server runs. */
final class ContentTags {
    private final Map<String, String> tags = new ConcurrentHashMap<>();

    /** The tag of the content of {@code resource}; the content is read once per description. */
    String of(Resource resource) {
        return tags.computeIfAbsent(resource.getDescription(), described -> weakDigest(resource));
    }

    // Weak, because Tomcat leaves an answer with a strong entity tag uncompressed.
    private static String weakDigest(Resource resource) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(resource.getContentAsByteArray());
            return "W/\"" + HexFormat.of().formatHex(digest) + "\"";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java platform has SHA-256", e);
        }
    }
}
