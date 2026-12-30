package werger;

import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/**
 * Keeps every unit-test context away from Supabase. It answers unavailable, so a waiting row is never counted as
 * removed.
 */
@Component
@Primary
class NoSignInProvider implements SignInRecords {
    @Override
    public Result<SignInRecordError, Void> delete(String subject) {
        return Result.err(new SignInRecordError.Unavailable("unit test"));
    }
}
