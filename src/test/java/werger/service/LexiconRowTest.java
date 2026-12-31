package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import werger.domain.PronunciationFix;
import werger.domain.PronunciationSay;
import werger.ports.Result;

class LexiconRowTest {
    private static PronunciationFix fix(String written, PronunciationSay say, Optional<String> note) {
        return new PronunciationFix(UUID.randomUUID(), "kmr", written, say, note, UUID.randomUUID(), Instant.EPOCH);
    }

    @Test
    void aWordIsTrimmedAndKeptInItsCase() {
        assertThat(LexiconRow.parseWritten("  AB ")).isEqualTo(Result.ok("AB"));
        assertThat(LexiconRow.parseWritten("Kurmancî")).isEqualTo(Result.ok("Kurmancî"));
    }

    @Test
    void aDecomposedLetterIsComposedSoTheSameWordIsOneKey() {
        assertThat(LexiconRow.parseWritten("kurmancî")).isEqualTo(Result.ok("kurmancî"));
    }

    @Test
    void theWrittenFormMustBeOneWordOfLetters() {
        assertThat(LexiconRow.parseWritten(" ")).isEqualTo(Result.err(new LexiconRowError.EmptyWritten()));
        assertThat(LexiconRow.parseWritten("two words"))
                .isEqualTo(Result.err(new LexiconRowError.NotOneWord("two words")));
        assertThat(LexiconRow.parseWritten("3D")).isEqualTo(Result.err(new LexiconRowError.NotOneWord("3D")));
        assertThat(LexiconRow.parseWritten("e.g")).isEqualTo(Result.err(new LexiconRowError.NotOneWord("e.g")));
    }

    @Test
    void aRespellingKeepsKurmanjiLettersAndCollapsesSpaces() {
        assertThat(LexiconRow.parseSay("  Yekîtiya   Ewropayê "))
                .isEqualTo(Result.ok(new PronunciationSay.Respelling("Yekîtiya Ewropayê")));
        assertThat(LexiconRow.parseSay("Çarşem-ê'Ş"))
                .isEqualTo(Result.ok(new PronunciationSay.Respelling("Çarşem-ê'Ş")));
    }

    @Test
    void aRespellingNamesEachForbiddenCharacterOnce() {
        assertThat(LexiconRow.parseSay("silav 2, silav 3."))
                .isEqualTo(Result.err(new LexiconRowError.ForbiddenCharacters("2,3.")));
        assertThat(LexiconRow.parseSay("θ\tx")).isEqualTo(Result.err(new LexiconRowError.ForbiddenCharacters("θ\t")));
    }

    @Test
    void phonemesAreWrittenBetweenSlashes() {
        assertThat(LexiconRow.parseSay(" / sɪlˈav / ")).isEqualTo(Result.ok(new PronunciationSay.Phonemes("sɪlˈav")));
        assertThat(LexiconRow.parseSay("/sɪl  ˈav/")).isEqualTo(Result.ok(new PronunciationSay.Phonemes("sɪl ˈav")));
    }

    @Test
    void phonemesNeedBothSlashesAndSomethingBetweenThem() {
        assertThat(LexiconRow.parseSay("")).isEqualTo(Result.err(new LexiconRowError.EmptySay()));
        assertThat(LexiconRow.parseSay("/")).isEqualTo(Result.err(new LexiconRowError.UnclosedPhonemes()));
        assertThat(LexiconRow.parseSay("/sɪl")).isEqualTo(Result.err(new LexiconRowError.UnclosedPhonemes()));
        assertThat(LexiconRow.parseSay("sɪl/")).isEqualTo(Result.err(new LexiconRowError.UnclosedPhonemes()));
        assertThat(LexiconRow.parseSay("/ /")).isEqualTo(Result.err(new LexiconRowError.EmptyPhonemes()));
    }

    @Test
    void aWrittenWordWithADirectionMarkIsRefusedForTheMark() {
        assertThat(LexiconRow.parseWritten("a\u200Fv"))
                .isEqualTo(Result.err(new LexiconRowError.DirectionMark(LexiconRowError.Column.WRITTEN)));
    }

    @Test
    void aRespellingWithADirectionMarkIsRefusedForTheMark() {
        assertThat(LexiconRow.parseSay("a\u202Ev"))
                .isEqualTo(Result.err(new LexiconRowError.DirectionMark(LexiconRowError.Column.SAY)));
    }

    @Test
    void phonemesCannotHoldADirectionMark() {
        assertThat(LexiconRow.parseSay("/sɪl\u202Eav/"))
                .isEqualTo(Result.err(new LexiconRowError.DirectionMark(LexiconRowError.Column.SAY)));
    }

    @Test
    void phonemesCannotHoldATabSlashOrLineBreak() {
        assertThat(LexiconRow.parseSay("/a\tb/c\nd/"))
                .isEqualTo(Result.err(new LexiconRowError.ForbiddenCharacters("\t/\n")));
    }

    @Test
    void aRowHasTheNoteOnlyWhenThereIsOne() {
        assertThat(LexiconRow.render(fix("AB", new PronunciationSay.Respelling("Yekîtiya Ewropayê"), Optional.empty())))
                .isEqualTo("AB\tYekîtiya Ewropayê");
        assertThat(LexiconRow.render(fix("silav", new PronunciationSay.Phonemes("sɪlˈav"), Optional.of("  "))))
                .isEqualTo("silav\t/sɪlˈav/");
    }

    @Test
    void aWordOfAHundredCharactersIsTheLongestAccepted() {
        assertThat(LexiconRow.parseWritten("a".repeat(100))).isEqualTo(Result.ok("a".repeat(100)));
        assertThat(LexiconRow.parseWritten("a".repeat(101)))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.WRITTEN, 100)));
    }

    @Test
    void aPronunciationOfThreeHundredCharactersIsTheLongestAccepted() {
        assertThat(LexiconRow.parseSay("a".repeat(300)))
                .isEqualTo(Result.ok(new PronunciationSay.Respelling("a".repeat(300))));
        assertThat(LexiconRow.parseSay("a".repeat(301)))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.SAY, 300)));
    }

    @Test
    void aNoteOfAThousandCharactersIsTheLongestAccepted() {
        assertThat(LexiconRow.parseNote(Optional.of("a".repeat(1_000))))
                .isEqualTo(Result.ok(Optional.of("a".repeat(1_000))));
        assertThat(LexiconRow.parseNote(Optional.of("a".repeat(1_001))))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.NOTE, 1_000)));
    }

    @Test
    void aBlankOrMissingNoteIsAbsent() {
        assertThat(LexiconRow.parseNote(Optional.of("  "))).isEqualTo(Result.ok(Optional.empty()));
        assertThat(LexiconRow.parseNote(Optional.empty())).isEqualTo(Result.ok(Optional.empty()));
    }

    @Test
    void theLimitCountsTheInputAsTypedIncludingOuterSpaces() {
        assertThat(LexiconRow.parseWritten(" ".repeat(100) + "a"))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.WRITTEN, 100)));
    }

    @Test
    void overlongCombiningMarksAreRefusedForTheirLengthNotTheirContent() {
        String marks = "\u0301\u0323".repeat(200);
        assertThat(LexiconRow.parseWritten("two words" + marks))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.WRITTEN, 100)));
        assertThat(LexiconRow.parseSay("a" + marks))
                .isEqualTo(Result.err(new LexiconRowError.TooLong(LexiconRowError.Column.SAY, 300)));
    }

    @Test
    void aNoteCannotBreakTheRowWithATabOrNewline() {
        assertThat(LexiconRow.render(fix(
                        "AB",
                        new PronunciationSay.Respelling("Yekîtiya Ewropayê"),
                        Optional.of(" the\tEuropean\nUnion "))))
                .isEqualTo("AB\tYekîtiya Ewropayê\tthe European Union");
    }

    @Test
    void aNoteCannotBreakTheRowWithAUnicodeLineSeparator() {
        assertThat(LexiconRow.render(fix(
                        "AB",
                        new PronunciationSay.Respelling("Yekîtiya Ewropayê"),
                        Optional.of("a\u2028b\u0085c\u2029d"))))
                .isEqualTo("AB\tYekîtiya Ewropayê\ta b c d");
    }
}
