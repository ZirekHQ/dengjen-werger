package werger.http;

import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import werger.domain.User;
import werger.ports.Result;
import werger.service.AccountDeletionService;
import werger.service.DeletionError;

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
     * Deletes the caller's own account. Approved contributions and their sources stay.
     *
     * @param user the signed-in user
     */
    @DeleteMapping("/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(User user) {
        switch (deletions.delete(user.id())) {
            case Result.Ok<DeletionError, Void> _ -> {}
            case Result.Err<DeletionError, Void>(DeletionError reason) -> {
                switch (reason) {
                    case DeletionError.UnknownUser _ -> throw SignedInUser.accountDeleted();
                }
            }
        }
    }
}
