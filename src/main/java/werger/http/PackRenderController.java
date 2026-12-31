package werger.http;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpStatus;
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

    /** Why a render was refused, and the zero-based position in the request of the entry that caused it. */
    record EntryProblem(String error, String detail, int entry) {}

    /** Why no pack was made, and the zero-based positions in the request of the entries that no pack keeps. */
    record NoSpelling(String error, String detail, List<Integer> omitted) {}

    /**
     * Renders the entries of {@code request} and stores nothing. One incomplete or too long entry refuses the whole
     * request. An entry eDeng would refuse, such as a spelling with an unknown sound, is left out.
     *
     * @param user the signed-in volunteer
     * @param request a language and its entries
     * @return 200 with the pack as plain text, or 422 with the code {@code invalid-language}, {@code invalid-entry},
     *     {@code too-many-entries} or, when no spelling can be kept, {@code no-spelling} with {@code omitted}, the
     *     positions of the entries that no pack keeps
     */
    @PostMapping("/packs/render")
    public ResponseEntity<Object> render(User user, @RequestBody RenderRequest request) {
        String code = Objects.requireNonNullElse(request.language(), "");
        if (!code.matches("[a-z]{3}")) {
            return PackEntryController.unprocessable("invalid-language", "a language code is three lowercase letters");
        }
        if (request.entries() == null) {
            return PackEntryController.invalidEntry();
        }
        if (request.entries().size() > MAX_ENTRIES) {
            return PackEntryController.unprocessable(
                    "too-many-entries", "a pack preview takes at most " + MAX_ENTRIES + " entries");
        }
        return preview(code, request.entries());
    }

    private static ResponseEntity<Object> preview(String code, List<PackEntryController.EntryForm> forms) {
        List<Optional<PackEntry>> drafts = forms.stream()
                .map(form -> Optional.ofNullable(form).flatMap(typed -> typed.draft(code)))
                .toList();
        int unusable = drafts.indexOf(Optional.<PackEntry>empty());
        return unusable < 0
                ? rendered(code, drafts.stream().map(Optional::orElseThrow).toList())
                : unusableEntry(unusable);
    }

    private static ResponseEntity<Object> unusableEntry(int position) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(new EntryProblem("invalid-entry", PackEntryController.INVALID_ENTRY_DETAIL, position));
    }

    private static ResponseEntity<Object> rendered(String code, List<PackEntry> drafts) {
        List<PackEntry> stored = drafts.stream().map(PackEntryService::asStored).toList();
        List<EntryView> views = stored.stream()
                .map(entry -> new EntryView(entry, PackEntryStatus.APPROVED))
                .toList();
        return PackFile.render(new Language(code, code), views, List.of())
                .map(pack -> ResponseEntity.ok().contentType(TEXT).<Object>body(pack))
                .orElseGet(() -> noSpelling(stored));
    }

    private static ResponseEntity<Object> noSpelling(List<PackEntry> entries) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(new NoSpelling(
                        "no-spelling",
                        "a pack needs at least one spelling that can be kept",
                        PackFile.omitted(entries)));
    }
}
