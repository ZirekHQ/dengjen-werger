package werger.http;

import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import werger.domain.User;
import werger.http.PronunciationFixController.Problem;
import werger.service.InviteError;
import werger.service.InviteService;

/** The calls that make and accept invitation links. The site sends no email: the speaker shares the link. */
@RestController
public class InviteController {
    private final InviteService service;

    /**
     * A new invitation.
     *
     * @param link what the speaker passes on
     */
    public record InviteResponse(URI link) {}

    /**
     * An accepted invitation.
     *
     * @param language the code of the language the user now speaks
     */
    public record AcceptedResponse(String language) {}

    /**
     * Serves invitations through {@code service}.
     *
     * @param service making and accepting links
     */
    public InviteController(InviteService service) {
        this.service = service;
    }

    /**
     * Makes an invitation link to a language.
     *
     * @param user the signed-in speaker
     * @param code the language
     * @return 201 with the link, 403 if the user does not speak the language, 404, or 409 if the user holds too many
     *     open links
     */
    @PostMapping("/languages/{code}/invites")
    public ResponseEntity<Object> invite(User user, @PathVariable String code) {
        return service.invite(user, code)
                .fold(
                        InviteController::refused,
                        link -> ResponseEntity.status(HttpStatus.CREATED).body(new InviteResponse(link)));
    }

    /**
     * Accepts an invitation link.
     *
     * @param user the signed-in volunteer
     * @param token the token of the link
     * @return 200 with the language, or 403, 404 or 409
     */
    @PostMapping("/invites/{token}/accept")
    public ResponseEntity<Object> accept(User user, @PathVariable String token) {
        return service.accept(user, token)
                .fold(InviteController::refused, language -> ResponseEntity.ok(new AcceptedResponse(language)));
    }

    private static ResponseEntity<Object> refused(InviteError error) {
        return switch (error) {
            case InviteError.Unknown _ ->
                problem(HttpStatus.NOT_FOUND, "invite-unknown", "this invitation link is not valid");
            case InviteError.OwnInvite _ ->
                problem(HttpStatus.FORBIDDEN, "own-invite", "you sent this link: give it to another speaker");
            case InviteError.Used _ ->
                problem(HttpStatus.CONFLICT, "invite-used", "somebody has already used this invitation link");
            case InviteError.Expired _ ->
                problem(HttpStatus.CONFLICT, "invite-expired", "this invitation link has expired");
            case InviteError.NotSpeaker _ ->
                problem(HttpStatus.FORBIDDEN, "not-a-speaker", "only a speaker of this language may do this");
            case InviteError.NoSuchLanguage _ -> problem(HttpStatus.NOT_FOUND, "not-found", "no such language");
            case InviteError.NotActive _ -> problem(HttpStatus.FORBIDDEN, "not-active", "account is no longer active");
            case InviteError.AccountDeleted _ -> throw SignedInUser.accountDeleted();
            case InviteError.TooManyLinks _ ->
                problem(
                        HttpStatus.CONFLICT,
                        "too-many-invites",
                        "you have " + InviteService.MAX_OPEN_LINKS
                                + " open invitation links for this language, which is the limit: "
                                + "a link frees its place when it is used or expires");
        };
    }

    private static ResponseEntity<Object> problem(HttpStatus status, String error, String detail) {
        return ResponseEntity.status(status).body(new Problem(error, detail));
    }
}
