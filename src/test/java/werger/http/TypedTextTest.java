package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import werger.domain.PackEntry;

class TypedTextTest {
    private static boolean emptiedByTheService(String text) {
        return PackEntry.storedForm(text).isEmpty();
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
    void anOverlongTextIsRefusedWithoutBeingNormalized() {
        // Java's NFC takes quadratic time on unordered combining marks, minutes for this many.
        String marks = "a" + "\u0301".repeat(500_000) + "\u0323".repeat(500_000);

        assertTimeoutPreemptively(
                Duration.ofSeconds(20),
                () -> assertThat(TypedText.entryText(marks, TypedText.MAX_KEY)).isFalse());
    }

    @Test
    void theShrinkBoundIsTheLongestCanonicalDecomposition() {
        int longest = IntStream.rangeClosed(0, Character.MAX_CODE_POINT)
                .mapToObj(c -> Normalizer.normalize(Character.toString(c), Normalizer.Form.NFD))
                .mapToInt(text -> text.codePointCount(0, text.length()))
                .max()
                .orElseThrow();

        assertThat(longest).isEqualTo(TypedText.MAX_NFC_SHRINK);
    }

    @Test
    void aTextThatShrinksByTheWholeBoundIsAccepted() {
        String decomposed = "\u03b1\u0313\u0300\u0345".repeat(TypedText.MAX_KEY);

        assertThat(TypedText.entryText(decomposed, TypedText.MAX_KEY)).isTrue();
    }

    @Test
    void exampleSoundsHoldNoControlCharacter() {
        assertThat(TypedText.examples(List.of("a\tb"))).isFalse();
        assertThat(TypedText.examples(List.of("a".repeat(TypedText.MAX_EXAMPLE))))
                .isTrue();
    }
}
