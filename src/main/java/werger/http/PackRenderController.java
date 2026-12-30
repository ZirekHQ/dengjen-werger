package werger.http;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import werger.domain.EntryView;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.User;
import werger.service.PackEntryService;
import werger.service.PackFile;

/** Shows the pack that unsaved entries would make, so that the page can try them out. */
@RestController
public class PackRenderController {
    private static final int MAX_ENTRIES = 2_000;
    private static final MediaType TEXT = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);

    /** The entries to render, as the volunteer typed them. */
    public record RenderRequest(String language, List<PackEntryController.EntryForm> entries) {}

    /**
     * Renders the entries of {@code request} and stores nothing. One incomplete or too long entry refuses the whole
     * request. An entry eDeng would refuse, such as a spelling with an unknown sound, is left out.
     *
     * @param user the signed-in volunteer
     * @param request a language and its entries
     * @return 200 with the pack as plain text, or 422 with the code {@code invalid-language}, {@code invalid-entry} or,
     *     when no spelling can be kept, {@code no-spelling}
     */
    @PostMapping("/packs/render")
    public ResponseEntity<Object> render(User user, @RequestBody RenderRequest request) {
        String code = Objects.requireNonNullElse(request.language(), "");
        if (!code.matches("[a-z]{3}")) {
            return PackEntryController.unprocessable("invalid-language", "a language code is three lowercase letters");
        }
        return views(code, request.entries())
                .map(views -> rendered(code, views))
                .orElseGet(PackEntryController::invalidEntry);
    }

    private static ResponseEntity<Object> rendered(String code, List<EntryView> views) {
        return PackFile.render(new Language(code, code), views, List.of())
                .map(pack -> ResponseEntity.ok().contentType(TEXT).<Object>body(pack))
                .orElseGet(() -> PackEntryController.unprocessable(
                        "no-spelling", "a pack needs at least one spelling that can be kept"));
    }

    /** Empty when there are too many entries or one of them is incomplete or too long. */
    private static Optional<List<EntryView>> views(String code, List<PackEntryController.EntryForm> forms) {
        if (forms == null || forms.size() > MAX_ENTRIES) {
            return Optional.empty();
        }
        List<PackEntry> drafts = forms.stream()
                .flatMap(form -> Optional.ofNullable(form).flatMap(f -> f.draft(code)).stream())
                .toList();
        return drafts.size() == forms.size()
                ? Optional.of(drafts.stream()
                        .map(draft -> new EntryView(PackEntryService.asStored(draft), PackEntryStatus.APPROVED))
                        .toList())
                : Optional.empty();
    }
}
