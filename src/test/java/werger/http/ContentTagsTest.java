package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

class ContentTagsTest {
    private final ContentTags tags = new ContentTags();

    private static Resource content(String text, String description) {
        return new ByteArrayResource(text.getBytes(StandardCharsets.UTF_8), description);
    }

    @Test
    void the_same_content_gives_the_same_weak_tag() {
        assertThat(tags.of(content("one", "a"))).startsWith("W/\"").isEqualTo(tags.of(content("one", "b")));
    }

    @Test
    void other_content_gives_another_tag() {
        assertThat(tags.of(content("one", "a"))).isNotEqualTo(tags.of(content("two", "b")));
    }

    @Test
    void the_content_is_read_once() throws IOException {
        Resource resource = spy(content("one", "a"));

        tags.of(resource);
        tags.of(resource);

        verify(resource, times(1)).getContentAsByteArray();
    }

    @Test
    void a_resource_that_cannot_be_read_is_reported() {
        Resource missing = new ClassPathResource("no-such-file");

        assertThatThrownBy(() -> tags.of(missing)).isInstanceOf(UncheckedIOException.class);
    }
}
