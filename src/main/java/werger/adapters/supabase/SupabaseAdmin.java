package werger.adapters.supabase;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse;
import org.springframework.web.client.RestClientException;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/** Deletes users through the Supabase Auth admin API. The secret key it sends bypasses row level security. */
public class SupabaseAdmin implements SignInRecords {
    private record Failure(@JsonProperty("error_code") String code) {}

    private final RestClient http;

    public SupabaseAdmin(RestClient.Builder builder, String projectUrl, String secretKey) {
        if (secretKey.isBlank()) {
            throw new IllegalArgumentException("werger.auth.supabase-secret-key is blank");
        }
        // The key goes in apikey only: Supabase rejects a secret key sent as a bearer token.
        this.http = builder.baseUrl(projectUrl)
                .defaultHeader("apikey", secretKey.strip())
                .build();
    }

    @Override
    public Result<SignInRecordError, Void> delete(String subject) {
        try {
            return http.delete()
                    .uri("/auth/v1/admin/users/{subject}", subject)
                    .exchange((_, response) -> outcome(response));
        } catch (RestClientException e) {
            // The message holds the URL with the subject, so only the type is kept.
            return Result.err(new SignInRecordError.Unavailable(e.getClass().getSimpleName()));
        }
    }

    private static Result<SignInRecordError, Void> outcome(ConvertibleClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        if (response.getStatusCode().is2xxSuccessful() || isUnknownUser(response)) {
            return Result.ok(null);
        }
        boolean refused = status == HttpStatus.UNAUTHORIZED.value() || status == HttpStatus.FORBIDDEN.value();
        return Result.err(
                refused
                        ? new SignInRecordError.Refused(status)
                        : new SignInRecordError.Unavailable("status " + status));
    }

    private static boolean isUnknownUser(ConvertibleClientHttpResponse response) throws IOException {
        if (response.getStatusCode().value() != HttpStatus.NOT_FOUND.value()) {
            return false;
        }
        try {
            Failure failure = response.bodyTo(Failure.class);
            return failure != null && "user_not_found".equals(failure.code());
        } catch (RestClientException _) {
            return false;
        }
    }
}
