package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.AccountDeletionService;
import werger.service.DeletionError;
import werger.service.SignInError;
import werger.service.SignInRecordState;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class MeControllerTest {
    private static final String SUBJECT = "supabase-user-1";

    @Autowired
    private MockMvc mvc;

    @Value("${werger.auth.supabase-secret-key}")
    private String secretKey;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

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
        when(signIns.signIn(SUBJECT)).thenReturn(Result.ok(user));
        return user;
    }

    private ResultActions deleteMe() throws Exception {
        return mvc.perform(
                delete("/me").with(jwt().jwt(token -> token.subject(SUBJECT))).with(csrf()));
    }

    @Test
    void deletesTheAccountOfTheCallerAndAnswersNoContent() throws Exception {
        User user = signedIn(UserStatus.ACTIVE);
        when(deletions.delete(user)).thenReturn(Result.ok(SignInRecordState.REMOVED));

        deleteMe().andExpect(status().isNoContent()).andExpect(content().string(""));

        verify(deletions).delete(user);
    }

    @Test
    void answersAcceptedWhileTheSignInRecordStillWaits() throws Exception {
        User user = signedIn(UserStatus.ACTIVE);
        when(deletions.delete(user)).thenReturn(Result.ok(SignInRecordState.PENDING));

        deleteMe().andExpect(status().isAccepted()).andExpect(content().string(""));
    }

    @Test
    void answersUnauthorizedWhenTheAccountIsAlreadyGone() throws Exception {
        User user = signedIn(UserStatus.ACTIVE);
        when(deletions.delete(user)).thenReturn(Result.err(new DeletionError.UnknownUser()));

        deleteMe().andExpect(status().isUnauthorized());
    }

    @Test
    void deletesTheAccountOfASuspendedPerson() throws Exception {
        User user = signedIn(UserStatus.SUSPENDED);
        when(deletions.delete(user)).thenReturn(Result.ok(SignInRecordState.REMOVED));

        deleteMe().andExpect(status().isNoContent());

        verify(deletions).delete(user);
    }

    @Test
    void refusesASuspendedPersonWhoAsksWhoTheyAre() throws Exception {
        signedIn(UserStatus.SUSPENDED);

        mvc.perform(get("/me").with(jwt().jwt(token -> token.subject(SUBJECT))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("account suspended"));
    }

    @Test
    void deletingTheAccountIsTheOnlyRequestThatAdmitsASuspendedPerson() {
        var admitting = mappings.getHandlerMethods().entrySet().stream()
                .filter(mapping -> Arrays.stream(mapping.getValue().getMethodParameters())
                        .anyMatch(parameter -> parameter.hasParameterAnnotation(AllowSuspended.class)))
                .map(mapping -> mapping.getKey().toString());

        assertThat(admitting).containsExactly("{DELETE [/me]}");
    }

    @Test
    void everyRequestThatNeedsASignInRefusesASuspendedPersonExceptDeletingTheAccount() {
        var open = mappings.getHandlerMethods().entrySet().stream()
                .filter(mapping ->
                        mapping.getValue().getBeanType().getPackageName().startsWith("werger"))
                .filter(mapping -> !isPublic(mapping.getKey()))
                .filter(mapping -> !refusesTheSuspended(mapping.getValue()))
                .map(mapping -> mapping.getKey().toString());

        assertThat(open).containsExactly("{DELETE [/me]}");
    }

    private static boolean isPublic(RequestMappingInfo mapping) {
        return List.of(SupabaseAuth.PUBLIC_PATHS).containsAll(mapping.getPatternValues());
    }

    private static boolean refusesTheSuspended(HandlerMethod handler) {
        return Arrays.stream(handler.getMethodParameters())
                .anyMatch(parameter -> parameter.getParameterType() == User.class
                        && !parameter.hasParameterAnnotation(AllowSuspended.class));
    }

    @Test
    void refusesTheSignInOfADeletedAccount() throws Exception {
        when(signIns.signIn(SUBJECT)).thenReturn(Result.err(new SignInError.DeletedSubject()));

        deleteMe()
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("this sign-in belongs to a deleted account"));

        verifyNoInteractions(deletions);
    }

    @Test
    void refusesARequestWithoutASignIn() throws Exception {
        mvc.perform(delete("/me").with(csrf())).andExpect(status().isUnauthorized());

        verifyNoInteractions(deletions);
    }

    @Test
    void thePageSettingsDoNotHoldTheSecretKey() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk()).andExpect(content().string(not(containsString(secretKey))));
    }
}
