package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.domain.BaseVoice;
import werger.domain.EntryView;
import werger.domain.PackEntryStatus;
import werger.domain.Role;
import werger.domain.Speech;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.ports.SynthesisError;
import werger.ports.VoiceCatalogue;

class BaseVoiceServiceTest {
    private static final Speech SPEECH = new Speech(new byte[] {1, 0}, 8000, 1, 2);
    private static final User SPEAKER = user(Role.CONTRIBUTOR);
    private static final User OTHER = user(Role.CONTRIBUTOR);
    private static final User MAINTAINER = user(Role.MAINTAINER);
    private static final BaseVoice ARABIC = new BaseVoice("ar-voice", "ar_JO", Set.of("a", "ʃ", "q"));
    private static final BaseVoice FARSI = new BaseVoice("fa-voice", "fa_IR", Set.of("a", "ʃ"));
    private static final BaseVoice ENGLISH = new BaseVoice("en-voice", "en_US", Set.of("a"));
    private static final List<BaseVoice> VOICES = List.of(ENGLISH, FARSI, ARABIC);

    private final List<String> events = new ArrayList<>();
    private final List<String> spoken = new ArrayList<>();
    private final StubEntries entries = new StubEntries();
    private Result<SynthesisError, List<BaseVoice>> installed = Result.ok(VOICES);
    private Function<String, Result<SynthesisError, Optional<BaseVoice>>> single =
            key -> Result.ok(amongInstalled(key));
    private BaseVoiceService service;

    private final class StubEntries extends PackEntryRepo {
        final List<EntryView> rows = new ArrayList<>();
        final Set<UUID> accepted = new LinkedHashSet<>(List.of(SPEAKER.id(), OTHER.id(), MAINTAINER.id()));
        final Set<UUID> speakers = new LinkedHashSet<>();
        Optional<String> stored = Optional.empty();

        StubEntries() {
            super(new JdbcTemplate());
        }

        @Override
        public boolean hasLanguage(String code) {
            return code.equals("zxx");
        }

        @Override
        public List<EntryView> list(String language) {
            return rows;
        }

        @Override
        public Optional<String> baseVoice(String language) {
            return stored;
        }

        @Override
        public void setBaseVoice(String language, String key) {
            events.add("store");
            stored = Optional.of(key);
        }

        @Override
        public boolean hasTerms(UUID user) {
            return accepted.contains(user);
        }

        @Override
        public boolean lockLanguage(String code) {
            return hasLanguage(code);
        }

        @Override
        public boolean hasSpeaker(String language) {
            return !speakers.isEmpty();
        }

        @Override
        public boolean isSpeaker(String language, UUID user) {
            return speakers.contains(user);
        }

        @Override
        public boolean addSpeaker(String language, UUID user) {
            return speakers.add(user);
        }
    }

    @BeforeEach
    void wire() {
        PackEntryService packEntries = new PackEntryService(
                entries,
                NoTransactions.accounts(NoTransactions.recording(events)),
                Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
                language -> events.add("publish"));
        service = new BaseVoiceService(entries, packEntries, new StubCatalogue(), (voice, phonemes) -> {
            spoken.add(voice + " " + phonemes);
            return Result.ok(SPEECH);
        });
    }

    private final class StubCatalogue implements VoiceCatalogue {
        @Override
        public Result<SynthesisError, List<BaseVoice>> voices() {
            events.add("voices");
            return installed;
        }

        @Override
        public Result<SynthesisError, Optional<BaseVoice>> voice(String key) {
            events.add("voice " + key);
            return single.apply(key);
        }
    }

    private Optional<BaseVoice> amongInstalled(String key) {
        return installed.fold(
                _ -> Optional.empty(),
                voices -> voices.stream().filter(v -> v.key().equals(key)).findFirst());
    }

    @Test
    void speechAsksOnlyForTheStoredVoice() {
        entries.stored = Optional.of("fa-voice");
        installed = Result.err(new SynthesisError.Unavailable("another voice does not load"));
        single = _ -> Result.ok(Optional.of(FARSI));

        assertThat(service.speak("zxx", List.of("a"))).isEqualTo(Result.ok(SPEECH));
        assertThat(events).containsExactly("voice fa-voice");
    }

    @Test
    void aGivenVoiceIsHeardInPlaceOfTheStoredOneAndNothingIsStored() {
        entries.stored = Optional.of("fa-voice");

        assertThat(service.speak("zxx", "ar-voice", List.of("q"))).isEqualTo(Result.ok(SPEECH));

        assertThat(spoken).containsExactly("ar-voice [q]");
        assertThat(entries.stored).contains("fa-voice");
        assertThat(events).containsExactly("voice ar-voice");
    }

    @Test
    void aGivenVoiceNeedsNoStoredOne() {
        assertThat(service.speak("zxx", "ar-voice", List.of("a"))).isEqualTo(Result.ok(SPEECH));

        assertThat(entries.stored).isEmpty();
    }

    @Test
    void aGivenVoiceThatIsBlankOrNotInstalledIsUnknownAndNeverTheStoredOne() {
        entries.stored = Optional.of("fa-voice");

        for (String key : List.of("removed", "", " ")) {
            assertThat(service.speak("zxx", key, List.of("a")))
                    .isEqualTo(Result.err(new BaseVoiceError.UnknownVoice()));
        }
        assertThat(spoken).isEmpty();
    }

    private static User user(Role role) {
        return new User(
                UUID.randomUUID(),
                "subject",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private static <T> T ok(Result<BaseVoiceError, T> result) {
        return result.fold(
                error -> {
                    throw new AssertionError(error.toString());
                },
                value -> value);
    }

    private static List<String> keys(List<BaseVoiceService.Ranked> ranked) {
        return ranked.stream().map(r -> r.voice().key()).toList();
    }

    @Test
    void voiceWithMostSharedSoundsRanksFirst() {
        var ranked = BaseVoiceService.ranked(Set.of("a", "ʃ", "q", "x"), VOICES);

        assertThat(keys(ranked)).containsExactly("ar-voice", "fa-voice", "en-voice");
        assertThat(ranked.getFirst().shared()).isEqualTo(3);
        assertThat(ranked.getFirst().total()).isEqualTo(4);
    }

    @Test
    void tiesRankByKey() {
        assertThat(keys(BaseVoiceService.ranked(Set.of("a"), VOICES)))
                .containsExactly("ar-voice", "en-voice", "fa-voice");
        assertThat(keys(BaseVoiceService.ranked(Set.of(), VOICES))).containsExactly("ar-voice", "en-voice", "fa-voice");
    }

    @Test
    void theSoundsOfALanguageComeFromItsLiveEntries() {
        entries.rows.add(new EntryView(PackEntries.consonant("ʃ"), PackEntryStatus.PENDING_REVIEW));
        entries.rows.add(new EntryView(PackEntries.consonant("ʃ"), PackEntryStatus.APPROVED));
        entries.rows.add(new EntryView(PackEntries.spelling("q", "q"), PackEntryStatus.LANDED));
        entries.rows.add(new EntryView(PackEntries.vowel("a"), PackEntryStatus.ONE_SPEAKER));
        entries.rows.add(new EntryView(PackEntries.vowel("o"), PackEntryStatus.REJECTED));
        entries.rows.add(new EntryView(PackEntries.spelling("u", "u"), PackEntryStatus.SUPERSEDED));

        var first = ok(service.choices("zxx")).voices().getFirst();

        assertThat(first.ranked().voice()).isEqualTo(ARABIC);
        assertThat(first.ranked().shared()).isEqualTo(3);
        assertThat(first.ranked().total()).isEqualTo(3);
    }

    @Test
    void theFirstVoiceIsSelectedUntilOneIsStored() {
        var choices = ok(service.choices("zxx"));

        assertThat(choices.voices())
                .extracting(BaseVoiceService.Choice::selected)
                .containsExactly(true, false, false);
        assertThat(choices.unavailable()).isEmpty();
    }

    @Test
    void theStoredVoiceIsSelected() {
        entries.stored = Optional.of("fa-voice");

        var choices = ok(service.choices("zxx"));

        assertThat(choices.voices())
                .filteredOn(BaseVoiceService.Choice::selected)
                .extracting(choice -> choice.ranked().voice())
                .containsExactly(FARSI);
        assertThat(choices.unavailable()).isEmpty();
    }

    @Test
    void aStoredVoiceThatIsNotListedLeavesNoneSelectedAndIsNamed() {
        entries.stored = Optional.of("removed");

        var choices = ok(service.choices("zxx"));

        assertThat(choices.voices())
                .extracting(BaseVoiceService.Choice::selected)
                .containsExactly(false, false, false);
        assertThat(choices.unavailable()).contains("removed");
    }

    @Test
    void aStoredVoiceIsNamedWhenNoVoiceIsListed() {
        entries.stored = Optional.of("removed");
        installed = Result.ok(List.of());

        var choices = ok(service.choices("zxx"));

        assertThat(choices.voices()).isEmpty();
        assertThat(choices.unavailable()).contains("removed");
    }

    @Test
    void anUnknownLanguageHasNoChoicesAndNoSpeech() {
        var unknown = Result.err(new BaseVoiceError.Refused(new EntryError.NotFound()));

        assertThat(service.choices("qqq")).isEqualTo(unknown);
        assertThat(service.speak("qqq", List.of("a"))).isEqualTo(unknown);
        assertThat(service.speak("qqq", "fa-voice", List.of("a"))).isEqualTo(unknown);
        assertThat(service.speak("qqq", "", List.of("a"))).isEqualTo(unknown);
        assertThat(events).isEmpty();
    }

    @Test
    void choosingAsksTheEngineBeforeTheTransactionAndStartsAPublishRunAfterTheCommit() {
        assertThat(service.choose(SPEAKER, "zxx", "fa-voice")).isEqualTo(Result.ok(null));

        assertThat(entries.stored).contains("fa-voice");
        assertThat(events).containsExactly("voices", "begin", "store", "commit", "publish");
        assertThat(entries.speakers).isEmpty();
    }

    @Test
    void choosingTheStoredVoiceAgainStartsNoPublishRun() {
        entries.stored = Optional.of("fa-voice");

        assertThat(service.choose(SPEAKER, "zxx", "fa-voice")).isEqualTo(Result.ok(null));

        assertThat(events).doesNotContain("publish");
    }

    @Test
    void aVoiceThatIsNotInstalledCannotBeChosen() {
        assertThat(service.choose(SPEAKER, "zxx", "removed")).isEqualTo(Result.err(new BaseVoiceError.UnknownVoice()));
        assertThat(entries.stored).isEmpty();
    }

    @Test
    void withTheEngineDownNothingIsChosen() {
        var down = new SynthesisError.Unavailable("down");
        installed = Result.err(down);

        assertThat(service.choose(SPEAKER, "zxx", "fa-voice"))
                .isEqualTo(Result.err(new BaseVoiceError.Speechless(down)));
        assertThat(service.choices("zxx")).isEqualTo(Result.err(new BaseVoiceError.Speechless(down)));
        assertThat(entries.stored).isEmpty();
    }

    @Test
    void onceALanguageHasASpeakerOnlySpeakersAndMaintainersChoose() {
        entries.speakers.add(SPEAKER.id());

        assertThat(service.choose(OTHER, "zxx", "fa-voice"))
                .isEqualTo(Result.err(new BaseVoiceError.Refused(new EntryError.NotASpeaker())));
        assertThat(entries.stored).isEmpty();
        assertThat(service.choose(MAINTAINER, "zxx", "fa-voice")).isEqualTo(Result.ok(null));
        assertThat(service.choose(SPEAKER, "zxx", "ar-voice")).isEqualTo(Result.ok(null));
    }

    @Test
    void choosingNeedsTheTerms() {
        entries.accepted.clear();

        assertThat(service.choose(SPEAKER, "zxx", "fa-voice"))
                .isEqualTo(Result.err(new BaseVoiceError.Refused(new EntryError.TermsMissing())));
    }

    @Test
    void speechIsInTheStoredVoice() {
        entries.stored = Optional.of("fa-voice");

        assertThat(service.speak("zxx", List.of("ʃ", " ", "a"))).isEqualTo(Result.ok(SPEECH));
        assertThat(spoken).containsExactly("fa-voice [ʃ,  , a]");
    }

    @Test
    void speechNeedsAStoredVoiceThatIsStillInstalled() {
        assertThat(service.speak("zxx", List.of("a"))).isEqualTo(Result.err(new BaseVoiceError.NoBaseVoice()));
        entries.stored = Optional.of("removed");
        assertThat(service.speak("zxx", List.of("a"))).isEqualTo(Result.err(new BaseVoiceError.NoBaseVoice()));
        assertThat(spoken).isEmpty();
    }

    @Test
    void theFirstPhonemeOutsideTheSoundSetIsNamedAndTheEngineNotCalled() {
        entries.stored = Optional.of("fa-voice");

        assertThat(service.speak("zxx", List.of("a", "q", "x")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"q\"")));
        assertThat(service.speak("zxx", List.of("\n")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"\\n\"")));
        assertThat(spoken).isEmpty();
    }

    @Test
    void aSymbolWrittenWithSeveralSoundsOfTheSetIsSpoken() {
        entries.stored = Optional.of("fa-voice");
        single = _ -> Result.ok(Optional.of(new BaseVoice("fa-voice", "fa_IR", Set.of("k", "ʰ", "a", "ː"))));

        assertThat(service.speak("zxx", List.of("kʰ", "aː"))).isEqualTo(Result.ok(SPEECH));
    }

    @Test
    void aSymbolWithOnePartMissingIsNamedWhole() {
        entries.stored = Optional.of("fa-voice");

        assertThat(service.speak("zxx", List.of("aʃ", "aː")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"aː\"")));
        assertThat(service.speak("zxx", List.of(""))).isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"\"")));
        assertThat(spoken).isEmpty();
    }

    private static BaseVoice voiceOf(String... soundSet) {
        return new BaseVoice("v", "kmr", Set.of(soundSet));
    }

    @Test
    void aSymbolTheVoiceHasAsGivenIsKept() {
        assertThat(voiceOf("\u0129", "i", "\u0303").formOf("\u0129")).contains("\u0129");
        assertThat(voiceOf("\u0129", "i", "\u0303").formOf("i\u0303")).contains("i\u0303");
    }

    @Test
    void anAccentedLetterIsReadInTheFormTheVoiceHas() {
        assertThat(voiceOf("\u0129").formOf("i\u0303")).contains("\u0129");
        assertThat(voiceOf("i", "\u0303").formOf("\u0129")).contains("i\u0303");
        assertThat(voiceOf("i\u0303", "ː").formOf("\u0129ː")).contains("i\u0303ː");
    }

    @Test
    void aVoiceWithOnlyTheBaseLetterDoesNotReadTheAccentedOne() {
        assertThat(voiceOf("i").formOf("\u0129")).isEmpty();
    }

    @Test
    void aFormThatTheLongestMatchReadsAsOtherSymbolsIsRefused() {
        assertThat(voiceOf("a", "i", "\u0303", "ai").formOf("a\u0129")).isEmpty();
    }

    @Test
    void speechSendsTheFormTheVoiceReads() {
        entries.stored = Optional.of("fa-voice");
        single = _ -> Result.ok(Optional.of(voiceOf("i", "\u0303")));

        assertThat(service.speak("zxx", List.of("\u0129", " ", "i"))).isEqualTo(Result.ok(SPEECH));
        assertThat(spoken).containsExactly("v [i\u0303,  , i]");
    }

    @Test
    void aRefusedLetterIsNamedAsTheCallerSentIt() {
        entries.stored = Optional.of("fa-voice");
        single = _ -> Result.ok(Optional.of(voiceOf("i")));

        assertThat(service.speak("zxx", List.of("\u0129")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"\u0129\"")));
        assertThat(spoken).isEmpty();
    }

    private void storedVoiceWith(String... soundSet) {
        entries.stored = Optional.of("fa-voice");
        single = _ -> Result.ok(Optional.of(voiceOf(soundSet)));
    }

    @Test
    void aRespelledSymbolThatTheSymbolBeforeItWouldMergeWithIsRefused() {
        storedVoiceWith("a", "i", "\u0303", "ai");

        assertThat(service.speak("zxx", List.of("a", "\u0129")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"\u0129\"")));
        assertThat(spoken).isEmpty();
    }

    @Test
    void aWordBreakKeepsARespelledSymbolApart() {
        storedVoiceWith("a", "i", "\u0303", "ai");

        assertThat(service.speak("zxx", List.of("a", " ", "\u0129"))).isEqualTo(Result.ok(SPEECH));
        assertThat(spoken).containsExactly("v [a,  , i\u0303]");
    }

    @Test
    void aRespelledSymbolThatTheSymbolAfterItWouldMergeWithIsRefused() {
        storedVoiceWith("a", "i", "\u0303", "\u0303a");

        assertThat(service.speak("zxx", List.of("\u0129", "a")))
                .isEqualTo(Result.err(new BaseVoiceError.UnknownPhoneme("\"\u0129\"")));
        assertThat(spoken).isEmpty();
    }

    @Test
    void anAmbiguousRequestWithoutARespelledSymbolIsSpoken() {
        storedVoiceWith("a", "i", "\u0303", "ai");

        assertThat(service.speak("zxx", List.of("a", "i"))).isEqualTo(Result.ok(SPEECH));
        assertThat(spoken).containsExactly("v [a, i]");
    }

    @Test
    void anAccentedLetterTheVoiceHasInPartsCountsAsShared() {
        var ranked = BaseVoiceService.ranked(Set.of("\u0129"), List.of(voiceOf("i", "\u0303")));

        assertThat(ranked.getFirst().shared()).isEqualTo(1);
    }

    @Test
    void symbolsWrittenWithSeveralSoundsCountAsShared() {
        var parts = new BaseVoice("parts", "de_DE", Set.of("t", "ʃ"));
        var one = new BaseVoice("one", "de_DE", Set.of("t"));

        var ranked = BaseVoiceService.ranked(Set.of("t", "tʃ"), List.of(one, parts));

        assertThat(keys(ranked)).containsExactly("parts", "one");
        assertThat(ranked.getFirst().shared()).isEqualTo(2);
    }
}
