package werger.http;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import werger.service.SignInService;

/**
 * Registers {@link SignedInUser} so controllers can take the signed-in user as a parameter, and lets a browser keep the
 * vendored files.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final SignInService signIns;
    private final Map<String, String> entityTags = new ConcurrentHashMap<>();

    /**
     * Resolves users through {@code signIns}.
     *
     * @param signIns decides which sign-ins have an account
     */
    public WebConfig(SignInService signIns) {
        this.signIns = signIns;
    }

    /**
     * Adds the signed-in user resolver.
     *
     * @param resolvers Spring MVC's resolver list
     */
    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new SignedInUser(signIns));
    }

    /**
     * Serves {@code /vendor/} to be kept and revalidated by entity tag.
     *
     * @param registry Spring MVC's static file registry
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // A jar gives every entry one fixed date, so only the content can tell two releases apart.
        registry.addResourceHandler("/vendor/**")
                .addResourceLocations("classpath:/static/vendor/")
                .setCacheControl(CacheControl.noCache())
                .setUseLastModified(false)
                .setEtagGenerator(this::entityTag);
    }

    private String entityTag(Resource resource) {
        return entityTags.computeIfAbsent(resource.getDescription(), described -> weakDigest(resource));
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
