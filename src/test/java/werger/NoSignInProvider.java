package werger;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/**
 * Keeps every unit-test context away from Supabase: the catch-up at start reads whatever database {@code DB_*} names. It
 * answers unavailable, so that a waiting row stays in that database.
 */
@Component
@Primary
class NoSignInProvider implements SignInRecords {
    @Override
    public Result<SignInRecordError, Void> delete(String subject) {
        return Result.err(new SignInRecordError.Unavailable("unit test"));
    }
}
