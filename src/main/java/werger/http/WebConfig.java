package werger.http;

import java.util.List;
import org.springframework.context.annotation.Configuration;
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
                .setEtagGenerator(new ContentTags()::of);
    }
}
