package werger.adapters.supabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;
import werger.ports.Result;
import werger.ports.SignInRecordError;

class SupabaseAdminTest {
    private static final String KEY = "sb_secret_test";

    private static Result<SignInRecordError, Void> delete(ResponseCreator answer) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://p.supabase.co/auth/v1/admin/users/subject-1"))
                .andExpect(method(HttpMethod.DELETE))
                .andExpect(header("apikey", KEY))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().string(""))
                .andRespond(answer);
        var result = new SupabaseAdmin(builder, "https://p.supabase.co", KEY).delete("subject-1");
        server.verify();
        return result;
    }

    private static ResponseCreator json(HttpStatus status, String body) {
        return withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @Test
    void successAndAMissingUserBothMeanTheRecordIsGone() {
        assertThat(delete(withStatus(HttpStatus.OK))).isEqualTo(Result.ok(null));
        String unknownUser = "{\"code\":404,\"error_code\":\"user_not_found\",\"msg\":\"User not found\"}";
        assertThat(delete(json(HttpStatus.NOT_FOUND, unknownUser))).isEqualTo(Result.ok(null));
    }

    @Test
    void anyOtherMissingThingIsAFailure() {
        Result<SignInRecordError, Void> unavailable = Result.err(new SignInRecordError.Unavailable("status 404"));

        assertThat(delete(json(HttpStatus.NOT_FOUND, "{\"error_code\":\"no_route\"}")))
                .isEqualTo(unavailable);
        assertThat(delete(withStatus(HttpStatus.NOT_FOUND))).isEqualTo(unavailable);
        assertThat(delete(json(HttpStatus.NOT_FOUND, "<html>"))).isEqualTo(unavailable);
    }

    @Test
    void aRefusedKeyIsToldApartFromAnOutage() {
        assertThat(delete(withStatus(HttpStatus.UNAUTHORIZED)))
                .isEqualTo(Result.err(new SignInRecordError.Refused(401)));
        assertThat(delete(withStatus(HttpStatus.FORBIDDEN))).isEqualTo(Result.err(new SignInRecordError.Refused(403)));
        assertThat(delete(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)))
                .isEqualTo(Result.err(new SignInRecordError.Unavailable("status 500")));
    }

    @Test
    void aTimeoutIsAFailureThatNamesNeitherTheSubjectNorTheKey() {
        var result = delete(withException(new SocketTimeoutException("subject-1 " + KEY)));

        assertThat(result).isInstanceOf(Result.Err.class);
        assertThat(result.toString()).doesNotContain("subject-1", KEY);
    }

    @Test
    void aBlankKeyStopsTheStartWithoutQuotingIt() {
        assertThatThrownBy(() -> new SupabaseAdmin(RestClient.builder(), "https://p.supabase.co", "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("werger.auth.supabase-secret-key is blank");
    }
}
