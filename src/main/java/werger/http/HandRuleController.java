package werger.http;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.http.PronunciationFixController.Problem;
import werger.service.EntryError;
import werger.service.HandRuleService;
import werger.service.HandRuleService.WaitingRule;

/** The maintainer's list of letter rules and sounds to add to eDeng by hand. */
@RestController
public class HandRuleController {
    private final HandRuleService service;

    /**
     * A waiting rule. {@code kind} is {@code sound} or {@code spelling}. The fields of the other kind are null, and so
     * are the examples when no entry has the rule any more.
     */
    public record RuleResponse(
            UUID id,
            String language,
            String kind,
            String letters,
            List<String> sounds,
            String symbol,
            SoundClass soundClass,
            String exampleWord,
            String exampleWritten,
            List<String> exampleSaid) {
        static RuleResponse of(WaitingRule waiting) {
            return switch (waiting.listed().rule()) {
                case HandRule.Letters letters -> spelling(waiting.listed(), letters, waiting.example());
                case HandRule.Phoneme phoneme -> sound(waiting.listed(), phoneme, waiting.example());
            };
        }

        private static Optional<PackEntry.Spelling> asSpelling(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Spelling spelling -> Optional.of(spelling);
                case PackEntry.Sound _ -> Optional.empty();
            };
        }

        private static Optional<PackEntry.Sound> asSound(PackEntry entry) {
            return switch (entry) {
                case PackEntry.Sound sound -> Optional.of(sound);
                case PackEntry.Spelling _ -> Optional.empty();
            };
        }

        private static RuleResponse spelling(
                ListedHandRule listed, HandRule.Letters rule, Optional<PackEntry> example) {
            Optional<PackEntry.Spelling> shown = example.flatMap(RuleResponse::asSpelling);
            return new RuleResponse(
                    listed.id(),
                    listed.language(),
                    "spelling",
                    rule.letters(),
                    rule.sounds(),
                    null,
                    null,
                    null,
                    shown.map(PackEntry.Spelling::exampleWritten).orElse(null),
                    shown.map(PackEntry.Spelling::exampleSaid).orElse(null));
        }

        private static RuleResponse sound(ListedHandRule listed, HandRule.Phoneme rule, Optional<PackEntry> example) {
            return new RuleResponse(
                    listed.id(),
                    listed.language(),
                    "sound",
                    null,
                    null,
                    rule.symbol(),
                    rule.soundClass(),
                    example.flatMap(RuleResponse::asSound)
                            .map(PackEntry.Sound::exampleWord)
                            .orElse(null),
                    null,
                    null);
        }
    }

    /**
     * Serves the list through {@code service}.
     *
     * @param service reads and confirms rules
     */
    public HandRuleController(HandRuleService service) {
        this.service = service;
    }

    /**
     * The waiting rules of all languages.
     *
     * @param user the signed-in maintainer
     * @return 200 with the rules, oldest first, or 403
     */
    @GetMapping("/hand-rules")
    public ResponseEntity<Object> waiting(User user) {
        return service.waiting(user)
                .fold(
                        PackEntryController::refused,
                        rules -> ResponseEntity.ok(
                                rules.stream().map(RuleResponse::of).toList()));
    }

    /**
     * Records that a rule was added to eDeng.
     *
     * @param user the signed-in maintainer
     * @param id the rule
     * @return 204, or 403, 404 or 409
     */
    @PostMapping("/hand-rules/{id}/confirm")
    public ResponseEntity<Object> confirm(User user, @PathVariable UUID id) {
        return service.confirm(user, id)
                .fold(
                        HandRuleController::refused,
                        done -> ResponseEntity.noContent().build());
    }

    private static ResponseEntity<Object> refused(EntryError error) {
        return switch (error) {
            case EntryError.NotFound _ ->
                ResponseEntity.status(HttpStatus.NOT_FOUND).body(new Problem("not-found", "no such rule"));
            case EntryError.Conflict _ ->
                ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(new Problem("conflict", "this rule is being changed; try again"));
            default -> PackEntryController.refused(error);
        };
    }
}
