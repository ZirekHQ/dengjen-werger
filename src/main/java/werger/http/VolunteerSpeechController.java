package werger.http;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import werger.domain.User;
import werger.service.BaseVoiceError;
import werger.service.BaseVoiceService;

/** Hearing a language that has no voice of its own, in a borrowed one. */
@RestController
public class VolunteerSpeechController {
    /** More than a spoken entry needs, and few enough to keep one request short. */
    public static final int MAX_PHONEMES = 300;

    private final BaseVoiceService service;

    public VolunteerSpeechController(BaseVoiceService service) {
        this.service = service;
    }

    record VoiceView(String key, String language, List<String> soundSet, int shared, int total, boolean selected) {}

    record VoicesView(List<VoiceView> voices, String unavailable) {}

    record ChoiceRequest(String key) {}

    record SpeechRequest(List<String> phonemes, String voice) {}

    @GetMapping("/languages/{code}/base-voices")
    public ResponseEntity<Object> voices(User user, @PathVariable String code) {
        return service.choices(code)
                .fold(VolunteerSpeechController::refused, choices -> ResponseEntity.ok(listing(choices)));
    }

    private static VoicesView listing(BaseVoiceService.Choices choices) {
        return new VoicesView(
                choices.voices().stream().map(VolunteerSpeechController::view).toList(),
                choices.unavailable().orElse(null));
    }

    @PutMapping("/languages/{code}/base-voice")
    public ResponseEntity<Object> choose(User user, @PathVariable String code, @RequestBody ChoiceRequest request) {
        String key = Optional.ofNullable(request.key()).orElse("");
        return service.choose(user, code, key)
                .fold(
                        VolunteerSpeechController::refused,
                        _ -> ResponseEntity.noContent().build());
    }

    @PostMapping("/languages/{code}/speech")
    public ResponseEntity<Object> speak(User user, @PathVariable String code, @RequestBody SpeechRequest request) {
        Optional<List<String>> phonemes =
                Optional.ofNullable(request.phonemes()).filter(VolunteerSpeechController::speakable);
        if (phonemes.isEmpty()) {
            return problem(
                    HttpStatus.BAD_REQUEST,
                    "invalid-phonemes",
                    "send 1 to " + MAX_PHONEMES + " phonemes, each a sound of the base voice or one space");
        }
        return Optional.ofNullable(request.voice())
                .map(key -> service.speak(code, key, phonemes.get()))
                .orElseGet(() -> service.speak(code, phonemes.get()))
                .fold(VolunteerSpeechController::refused, ListeningController::audio);
    }

    private static boolean speakable(List<String> phonemes) {
        return phonemes.size() <= MAX_PHONEMES
                && phonemes.stream().allMatch(VolunteerSpeechController::wellFormed)
                && !phonemes.stream().filter(Objects::nonNull).allMatch(String::isBlank);
    }

    private static boolean wellFormed(String phoneme) {
        return phoneme != null
                && !phoneme.isEmpty()
                && TypedText.fits(phoneme, TypedText.MAX_KEY)
                && TypedText.storable(phoneme);
    }

    private static VoiceView view(BaseVoiceService.Choice choice) {
        BaseVoiceService.Ranked ranked = choice.ranked();
        return new VoiceView(
                ranked.voice().key(),
                ranked.voice().language(),
                ranked.voice().soundSet().stream().sorted().toList(),
                ranked.shared(),
                ranked.total(),
                choice.selected());
    }

    private static ResponseEntity<Object> refused(BaseVoiceError error) {
        return switch (error) {
            case BaseVoiceError.Refused(var cause) -> PackEntryController.refused(cause);
            case BaseVoiceError.Speechless(var cause) -> ListeningController.failed(cause);
            case BaseVoiceError.UnknownVoice _ ->
                PackEntryController.unprocessable("unknown-voice", "this voice is not installed");
            case BaseVoiceError.NoBaseVoice _ ->
                problem(HttpStatus.CONFLICT, "no-base-voice", "choose a base voice first");
            case BaseVoiceError.UnknownPhoneme(var quoted) ->
                PackEntryController.unprocessable("unknown-phoneme", "the base voice has no sound " + quoted);
        };
    }

    private static ResponseEntity<Object> problem(HttpStatus status, String error, String detail) {
        return ResponseEntity.status(status).body(new PronunciationFixController.Problem(error, detail));
    }
}
