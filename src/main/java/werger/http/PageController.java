package werger.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/**
 * Serves the page with its sign-in settings written into it: where Supabase Auth is and the project's publishable key.
 * Both are public by design; the key only lets a browser ask Supabase to sign someone in.
 */
@RestController
public class PageController {
    // Outside the static folders, so the unfilled page is served at no path.
    private static final String TEMPLATE = "page/index.html";

    private final String page;

    /**
     * Fills the page once with a project that has no custom domain.
     *
     * @param supabaseUrl the Supabase project URL
     * @param publishableKey the project's publishable (anon) key
     * @throws IOException if the page cannot be read
     * @throws IllegalArgumentException if the URL is not {@code https://<project>.supabase.co} or the key is blank
     */
    public PageController(String supabaseUrl, String publishableKey) throws IOException {
        this(supabaseUrl, "", publishableKey);
    }

    /**
     * Fills the page once with the configured project.
     *
     * @param supabaseUrl the Supabase project URL
     * @param customDomain the project's custom domain, which the page then uses, or blank
     * @param publishableKey the project's publishable (anon) key
     * @throws IOException if the page cannot be read
     * @throws IllegalArgumentException if the URL is not {@code https://<project>.supabase.co}, the custom domain is
     *     not a host name outside {@code supabase.co}, or the key is blank
     */
    @Autowired
    public PageController(
            @Value("${werger.auth.supabase-url}") String supabaseUrl,
            @Value("${werger.auth.supabase-custom-domain}") String customDomain,
            @Value("${werger.auth.supabase-publishable-key}") String publishableKey)
            throws IOException {
        if (publishableKey.isBlank()) {
            throw new IllegalArgumentException("werger.auth.supabase-publishable-key is blank");
        }
        this.page = new ClassPathResource(TEMPLATE)
                .getContentAsString(StandardCharsets.UTF_8)
                .replace("{{supabaseUrl}}", escaped(SupabaseAuth.pageUrl(supabaseUrl, customDomain)))
                .replace("{{publishableKey}}", escaped(publishableKey));
    }

    private static String escaped(String value) {
        return HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name());
    }

    @GetMapping(
            path = {"/", "/index.html"},
            produces = "text/html;charset=UTF-8")
    public String page() {
        return page;
    }
}
