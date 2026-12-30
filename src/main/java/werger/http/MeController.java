package werger.http;

import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import werger.domain.User;
import werger.ports.Result;
import werger.service.AccountDeletionService;
import werger.service.DeletionError;
import werger.service.SignInRecordState;

/** The signed-in volunteer's own account: who they are, and its deletion. */
@RestController
public class MeController {
    /** The fields the page needs about the signed-in volunteer; no contact details. */
    public record Me(UUID id, String role, String timezone) {}

    private final AccountDeletionService deletions;

    /**
     * Deletes accounts through {@code deletions}.
     *
     * @param deletions purges a volunteer's account
     */
    public MeController(AccountDeletionService deletions) {
        this.deletions = deletions;
    }

    /**
     * The signed-in volunteer, created on their first sign-in.
     *
     * @param user the signed-in user
     * @return their id, role and timezone
     */
    @GetMapping("/me")
    public Me me(User user) {
        return new Me(
                user.id(),
                user.role().name().toLowerCase(Locale.ROOT),
                user.timezone().getId());
    }

    /**
     * Deletes the caller's own account, also when it is suspended. Approved contributions and their sources stay.
     *
     * @param user the signed-in user
     * @return 204 when the sign-in record is gone too, 202 while it still waits, and 401 when the account is already
     *     deleted
     */
    @DeleteMapping("/me")
    public ResponseEntity<Void> delete(@AllowSuspended User user) {
        return switch (deletions.delete(user)) {
            case Result.Ok<DeletionError, SignInRecordState>(SignInRecordState state) -> deleted(state);
            case Result.Err<DeletionError, SignInRecordState>(DeletionError reason) -> throw refused(reason);
        };
    }

    private static ResponseStatusException refused(DeletionError reason) {
        return switch (reason) {
            case DeletionError.UnknownUser _ -> SignedInUser.accountDeleted();
        };
    }

    /** 204 once the sign-in record is gone too, 202 while it still waits. */
    private static ResponseEntity<Void> deleted(SignInRecordState state) {
        HttpStatus status = switch (state) {
            case REMOVED -> HttpStatus.NO_CONTENT;
            case PENDING -> HttpStatus.ACCEPTED;
        };
        return ResponseEntity.status(status).build();
    }
}
