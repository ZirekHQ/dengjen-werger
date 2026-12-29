package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TypedTextTest {
    private static boolean emptiedByTheService(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).strip().isEmpty();
    }

    @Test
    void noFilledTextIsEmptyAfterNormalization() {
        List<String> emptied = IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
                .mapToObj(Character::toString)
                .flatMap(one -> List.of(one, one + "\u00a0", "\u00a0" + one, one + "\u001c").stream())
                .filter(text -> TypedText.filled(text, TypedText.MAX_KEY) && emptiedByTheService(text))
                .toList();

        assertThat(emptied).isEmpty();
    }

    @Test
    void exampleSoundsHoldNoControlCharacter() {
        assertThat(TypedText.examples(List.of("a\tb"))).isFalse();
        assertThat(TypedText.examples(List.of("a".repeat(TypedText.MAX_EXAMPLE))))
                .isTrue();
    }
}
