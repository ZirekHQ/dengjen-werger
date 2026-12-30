package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.adapters.db.PackEntryRepo;
import werger.domain.BaseVoice;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.Speech;
import werger.domain.User;
import werger.ports.PhonemeSynthesizer;
import werger.ports.Result;
import werger.ports.VoiceCatalogue;

/** The borrowed voice that a language without its own is heard in. No call holds a transaction around the engine. */
public class BaseVoiceService {
    private static final String WORD_BREAK = " ";

    private final PackEntryRepo entries;
    private final PackEntryService packEntries;
    private final VoiceCatalogue catalogue;
    private final PhonemeSynthesizer synthesizer;

    /**
     * A voice with the number of the language's sounds that it accepts.
     *
     * @param voice the voice
     * @param shared how many of the language's sounds the voice accepts
     * @param total how many sounds the language has
     */
    public record Ranked(BaseVoice voice, int shared, int total) {}

    /** A ranked voice; {@code selected} marks the one the page starts with. */
    public record Choice(Ranked ranked, boolean selected) {}

    public BaseVoiceService(
            PackEntryRepo entries,
            PackEntryService packEntries,
            VoiceCatalogue catalogue,
            PhonemeSynthesizer synthesizer) {
        this.entries = entries;
        this.packEntries = packEntries;
        this.catalogue = catalogue;
        this.synthesizer = synthesizer;
    }

    /** The voices that share the most of {@code sounds} come first; ties go by key. */
    public static List<Ranked> ranked(Set<String> sounds, List<BaseVoice> voices) {
        return voices.stream()
                .map(voice -> new Ranked(voice, shared(sounds, voice), sounds.size()))
                .sorted(Comparator.comparingInt(Ranked::shared)
                        .reversed()
                        .thenComparing(ranked -> ranked.voice().key()))
                .toList();
    }

    public Result<BaseVoiceError, List<Choice>> choices(String language) {
        return installed(language).fold(Result::err, voices -> Result.ok(choices(language, voices)));
    }

    /** Stores {@code key} as the voice of the language, under the rules that entries follow. */
    public Result<BaseVoiceError, Void> choose(User by, String language, String key) {
        return installed(language)
                .fold(
                        Result::err,
                        voices -> find(voices, key).isPresent()
                                ? store(by, language, key)
                                : Result.err(new BaseVoiceError.UnknownVoice()));
    }

    /** Speaks in the stored voice only, so that what is heard matches the voice the pack names. */
    public Result<BaseVoiceError, Speech> speak(String language, List<String> phonemes) {
        if (!entries.hasLanguage(language)) {
            return Result.err(unknownLanguage());
        }
        Optional<String> stored = entries.baseVoice(language);
        if (stored.isEmpty()) {
            return Result.err(new BaseVoiceError.NoBaseVoice());
        }
        return installed()
                .fold(
                        Result::err,
                        voices -> find(voices, stored.get())
                                .map(voice -> speak(voice, phonemes))
                                .orElseGet(() -> Result.err(new BaseVoiceError.NoBaseVoice())));
    }

    private Result<BaseVoiceError, List<BaseVoice>> installed(String language) {
        return entries.hasLanguage(language) ? installed() : Result.err(unknownLanguage());
    }

    private Result<BaseVoiceError, List<BaseVoice>> installed() {
        return catalogue.voices().fold(error -> Result.err(new BaseVoiceError.Speechless(error)), Result::ok);
    }

    private static BaseVoiceError unknownLanguage() {
        return new BaseVoiceError.Refused(new EntryError.NotFound());
    }

    private List<Choice> choices(String language, List<BaseVoice> voices) {
        List<Ranked> ranked = ranked(sounds(entries.list(language)), voices);
        Optional<String> selected = entries.baseVoice(language)
                .filter(key -> find(voices, key).isPresent())
                .or(() -> ranked.stream().findFirst().map(first -> first.voice().key()));
        return ranked.stream()
                .map(r -> new Choice(r, selected.equals(Optional.of(r.voice().key()))))
                .toList();
    }

    private Result<BaseVoiceError, Void> store(User by, String language, String key) {
        return packEntries
                .chooseBaseVoice(by, language, key)
                .fold(error -> Result.err(new BaseVoiceError.Refused(error)), Result::ok);
    }

    private Result<BaseVoiceError, Speech> speak(BaseVoice voice, List<String> phonemes) {
        Optional<String> unknown = phonemes.stream()
                .filter(symbol ->
                        !symbol.equals(WORD_BREAK) && !voice.soundSet().contains(symbol))
                .findFirst();
        if (unknown.isPresent()) {
            return Result.err(new BaseVoiceError.UnknownPhoneme(PackFile.quoted(unknown.get())));
        }
        return synthesizer
                .speak(voice.key(), phonemes)
                .fold(error -> Result.err(new BaseVoiceError.Speechless(error)), Result::ok);
    }

    private static Optional<BaseVoice> find(List<BaseVoice> voices, String key) {
        return voices.stream().filter(voice -> voice.key().equals(key)).findFirst();
    }

    private static int shared(Set<String> sounds, BaseVoice voice) {
        return (int) sounds.stream().filter(voice.soundSet()::contains).count();
    }

    private static Set<String> sounds(List<EntryView> views) {
        return views.stream()
                .filter(view -> live(view.status()))
                .flatMap(view -> sounds(view.entry()))
                .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean live(PackEntryStatus status) {
        return switch (status) {
            case PENDING_REVIEW, APPROVED, ONE_SPEAKER, LANDED -> true;
            case REJECTED, SUPERSEDED -> false;
        };
    }

    private static Stream<String> sounds(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> Stream.of(sound.symbol());
            case PackEntry.Spelling spelling -> spelling.sounds().stream();
        };
    }
}
