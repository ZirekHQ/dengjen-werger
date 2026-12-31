package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** What the served page promises to a reader who uses a keyboard or a screen reader. */
class StaticPageTest {

    private static String page;

    @BeforeAll
    static void readPage() throws IOException {
        page = new ClassPathResource("page/index.html").getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> all(String regex) {
        return Pattern.compile(regex, Pattern.DOTALL)
                .matcher(page)
                .results()
                .map(MatchResult::group)
                .toList();
    }

    private static List<String> values(String attribute, List<String> elements) {
        var pattern = Pattern.compile("\\s" + attribute + "=\"([^\"]*)\"");
        return elements.stream()
                .flatMap(element -> pattern.matcher(element).results().limit(1))
                .map(match -> match.group(1))
                .toList();
    }

    @Test
    void hasTheSectionsOfTheVolunteersPage() {
        assertThat(values("id", all("<section\\b[^>]*>"))).contains("language", "sounds", "spelling", "review-entries");
    }

    @Test
    void hidesEverySectionUntilThePageKnowsWhoIsThere() {
        assertThat(all("<section\\b[^>]*>"))
                .allSatisfy(section -> assertThat(section).contains(" hidden"));
    }

    @Test
    void labelsEveryField() {
        var fields = all("<(input|select|textarea)\\b[^>]*>");

        assertThat(values("id", fields)).hasSameSizeAs(fields);
        assertThat(values("for", all("<label\\b[^>]*>"))).containsAll(values("id", fields));
    }

    @Test
    void namesEveryButton() {
        assertThat(all("<button\\b[^>]*>.*?</button>"))
                .isNotEmpty()
                .allSatisfy(button -> assertThat(button.contains("aria-label=\"")
                                || !button.replaceAll("<[^>]*>", "").isBlank())
                        .as(button)
                        .isTrue());
    }

    @Test
    void givesNoIdTwice() {
        assertThat(values("id", all("<[a-z][^>]*>"))).isNotEmpty().doesNotHaveDuplicates();
    }
}
