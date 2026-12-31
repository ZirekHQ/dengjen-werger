package werger.service;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import werger.adapters.db.PackEntryRepo;
import werger.domain.BaseVoice;
import werger.domain.EntryView;
import werger.domain.PackEntry;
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

    /**
     * A ranked voice; {@code selected} marks the stored one, or the first when none is stored. No voice is marked when
     * the stored one is not listed.
     */
    public record Choice(Ranked ranked, boolean selected) {}

    /** The listed voices; {@code unavailable} is the stored key when none of them has it. */
    public record Choices(List<Choice> voices, Optional<String> unavailable) {}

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

    public Result<BaseVoiceError, Choices> choices(String language) {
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

    /** Speaks in the stored voice, so that what is heard matches the voice the pack names. */
    public Result<BaseVoiceError, Speech> speak(String language, List<String> phonemes) {
        if (!entries.hasLanguage(language)) {
            return Result.err(unknownLanguage());
        }
        return entries.baseVoice(language)
                .map(stored -> speakIn(stored, phonemes, new BaseVoiceError.NoBaseVoice()))
                .orElseGet(() -> Result.err(new BaseVoiceError.NoBaseVoice()));
    }

    /** Speaks in the voice {@code key} and stores nothing, so that voices can be compared before one is chosen. */
    public Result<BaseVoiceError, Speech> speak(String language, String key, List<String> phonemes) {
        if (!entries.hasLanguage(language)) {
            return Result.err(unknownLanguage());
        }
        return speakIn(key, phonemes, new BaseVoiceError.UnknownVoice());
    }

    private Result<BaseVoiceError, Speech> speakIn(String key, List<String> phonemes, BaseVoiceError missing) {
        return catalogue
                .voice(key)
                .fold(
                        error -> Result.err(new BaseVoiceError.Speechless(error)),
                        found -> found.map(voice -> speak(voice, phonemes)).orElseGet(() -> Result.err(missing)));
    }

    private Result<BaseVoiceError, List<BaseVoice>> installed(String language) {
        if (!entries.hasLanguage(language)) {
            return Result.err(unknownLanguage());
        }
        return catalogue.voices().fold(error -> Result.err(new BaseVoiceError.Speechless(error)), Result::ok);
    }

    private static BaseVoiceError unknownLanguage() {
        return new BaseVoiceError.Refused(new EntryError.NotFound());
    }

    private Choices choices(String language, List<BaseVoice> voices) {
        List<Ranked> ranked = ranked(sounds(entries.list(language)), voices);
        Optional<String> stored = entries.baseVoice(language);
        Optional<String> selected = stored.or(
                () -> ranked.stream().findFirst().map(first -> first.voice().key()));
        List<Choice> listed = ranked.stream()
                .map(r -> new Choice(r, selected.equals(Optional.of(r.voice().key()))))
                .toList();
        return new Choices(listed, stored.filter(key -> find(voices, key).isEmpty()));
    }

    private Result<BaseVoiceError, Void> store(User by, String language, String key) {
        return packEntries
                .chooseBaseVoice(by, language, key)
                .fold(error -> Result.err(new BaseVoiceError.Refused(error)), Result::ok);
    }

    private Result<BaseVoiceError, Speech> speak(BaseVoice voice, List<String> phonemes) {
        List<Optional<String>> forms =
                phonemes.stream().map(symbol -> form(voice, symbol)).toList();
        int unread = forms.indexOf(Optional.<String>empty());
        if (unread >= 0) {
            return unknownPhoneme(phonemes.get(unread));
        }
        List<String> read = forms.stream().map(Optional::orElseThrow).toList();
        OptionalInt merged = voice.mergedRespelling(phonemes, read);
        if (merged.isPresent()) {
            return unknownPhoneme(phonemes.get(merged.getAsInt()));
        }
        return synthesizer
                .speak(voice.key(), read)
                .fold(error -> Result.err(new BaseVoiceError.Speechless(error)), Result::ok);
    }

    private static Result<BaseVoiceError, Speech> unknownPhoneme(String symbol) {
        return Result.err(new BaseVoiceError.UnknownPhoneme(PackFile.quoted(symbol)));
    }

    private static Optional<String> form(BaseVoice voice, String symbol) {
        return symbol.equals(WORD_BREAK) ? Optional.of(symbol) : voice.formOf(symbol);
    }

    private static Optional<BaseVoice> find(List<BaseVoice> voices, String key) {
        return voices.stream().filter(voice -> voice.key().equals(key)).findFirst();
    }

    private static int shared(Set<String> sounds, BaseVoice voice) {
        return (int)
                sounds.stream().filter(sound -> voice.formOf(sound).isPresent()).count();
    }

    private static Set<String> sounds(List<EntryView> views) {
        return views.stream()
                .filter(view -> view.status().live())
                .flatMap(view -> sounds(view.entry()))
                .collect(Collectors.toUnmodifiableSet());
    }

    private static Stream<String> sounds(PackEntry entry) {
        return switch (entry) {
            case PackEntry.Sound sound -> Stream.of(sound.symbol());
            case PackEntry.Spelling spelling -> spelling.sounds().stream();
        };
    }
}
