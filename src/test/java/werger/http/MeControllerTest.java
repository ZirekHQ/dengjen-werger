package werger.http;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.AccountDeletionService;
import werger.service.DeletionError;
import werger.service.SignInError;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class MeControllerTest {
    private static final String SUBJECT = "supabase-user-1";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private AccountDeletionService deletions;

    private static User user(UserStatus status) {
        return new User(
                UUID.randomUUID(),
                SUBJECT,
                Role.CONTRIBUTOR,
                status,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private User signedIn(UserStatus status) {
        User user = user(status);
        when(signIns.signIn(eq(SUBJECT), any())).thenReturn(Result.ok(user));
        return user;
    }

    private ResultActions deleteMe() throws Exception {
        return mvc.perform(
                delete("/me").with(jwt().jwt(token -> token.subject(SUBJECT))).with(csrf()));
    }

    @Test
    void deletesTheAccountOfTheCallerAndAnswersNoContent() throws Exception {
        User user = signedIn(UserStatus.ACTIVE);
        when(deletions.delete(user.id())).thenReturn(Result.ok(null));

        deleteMe().andExpect(status().isNoContent()).andExpect(content().string(""));

        verify(deletions).delete(user.id());
    }

    @Test
    void answersUnauthorizedWhenTheAccountIsAlreadyGone() throws Exception {
        User user = signedIn(UserStatus.ACTIVE);
        when(deletions.delete(user.id())).thenReturn(Result.err(new DeletionError.UnknownUser()));

        deleteMe().andExpect(status().isUnauthorized());
    }

    @Test
    void refusesASuspendedAccount() throws Exception {
        signedIn(UserStatus.SUSPENDED);

        deleteMe().andExpect(status().isForbidden());

        verifyNoInteractions(deletions);
    }

    @Test
    void refusesASignInFromBeforeTheDeletion() throws Exception {
        when(signIns.signIn(eq(SUBJECT), any())).thenReturn(Result.err(new SignInError.SignedInBeforeDeletion()));

        deleteMe().andExpect(status().isUnauthorized());

        verifyNoInteractions(deletions);
    }

    @Test
    void refusesARequestWithoutASignIn() throws Exception {
        mvc.perform(delete("/me").with(csrf())).andExpect(status().isUnauthorized());

        verifyNoInteractions(deletions);
    }
}
