package werger.http;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.InviteError;
import werger.service.InviteService;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class InviteControllerTest {
    private static final String SUBJECT = "supabase-user-1";
    private static final User ACTIVE = new User(
            UUID.randomUUID(),
            SUBJECT,
            Role.CONTRIBUTOR,
            UserStatus.ACTIVE,
            ZoneId.of("UTC"),
            Optional.empty(),
            Optional.empty(),
            false);
    private static final String INVITES = "/languages/kmr/invites";
    private static final String ACCEPT = "/invites/abc/accept";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private InviteService service;

    @BeforeEach
    void signIn() {
        when(signIns.signIn(eq(SUBJECT), any())).thenReturn(Result.ok(ACTIVE));
    }

    private static MockHttpServletRequestBuilder signedIn(String path) {
        return post(path).with(jwt().jwt(token -> token.subject(SUBJECT)));
    }

    @Test
    void an_invitation_answers_created_with_the_link() throws Exception {
        when(service.invite(ACTIVE, "kmr")).thenReturn(Result.ok(URI.create("https://werger.example.org/?invite=abc")));

        mvc.perform(signedIn(INVITES))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.link").value("https://werger.example.org/?invite=abc"));
    }

    @Test
    void accepting_answers_the_language() throws Exception {
        when(service.accept(ACTIVE, "abc")).thenReturn(Result.ok("kmr"));

        mvc.perform(signedIn(ACCEPT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.language").value("kmr"));
    }

    @Test
    void a_refused_invitation_says_why() throws Exception {
        expectNoInvitation(new InviteError.NotSpeaker(), 403, "not-a-speaker");
        expectNoInvitation(new InviteError.NoSuchLanguage(), 404, "not-found");
        expectNoInvitation(new InviteError.TooManyLinks(), 409, "too-many-invites");
    }

    @Test
    void the_limit_answer_says_how_a_place_comes_free() throws Exception {
        when(service.invite(ACTIVE, "kmr")).thenReturn(Result.err(new InviteError.TooManyLinks()));

        mvc.perform(signedIn(INVITES))
                .andExpect(jsonPath("$.detail")
                        .value("you have 5 open invitation links for this language, which is the limit: "
                                + "a link frees its place when it is used or expires"));
    }

    private void expectNoInvitation(InviteError error, int status, String code) throws Exception {
        when(service.invite(ACTIVE, "kmr")).thenReturn(Result.err(error));

        mvc.perform(signedIn(INVITES))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.error").value(code))
                .andExpect(jsonPath("$.detail").isNotEmpty());
    }

    private void expectRefusal(InviteError error, int status, String code, String detail) throws Exception {
        when(service.accept(ACTIVE, "abc")).thenReturn(Result.err(error));

        mvc.perform(signedIn(ACCEPT))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.error").value(code))
                .andExpect(jsonPath("$.detail").value(detail));
    }

    @Test
    void a_refused_link_says_why() throws Exception {
        expectRefusal(new InviteError.Unknown(), 404, "invite-unknown", "this invitation link is not valid");
        expectRefusal(new InviteError.OwnInvite(), 403, "own-invite", "you sent this link: give it to another speaker");
        expectRefusal(new InviteError.Used(), 409, "invite-used", "somebody has already used this invitation link");
        expectRefusal(new InviteError.Expired(), 409, "invite-expired", "this invitation link has expired");
        expectRefusal(new InviteError.NotActive(), 403, "not-active", "account is no longer active");
    }

    @Test
    void an_account_deleted_during_the_request_is_told_to_sign_in_again() throws Exception {
        when(service.invite(ACTIVE, "kmr")).thenReturn(Result.err(new InviteError.AccountDeleted()));
        when(service.accept(ACTIVE, "abc")).thenReturn(Result.err(new InviteError.AccountDeleted()));

        mvc.perform(signedIn(INVITES)).andExpect(status().isUnauthorized());
        mvc.perform(signedIn(ACCEPT)).andExpect(status().isUnauthorized());
    }

    @Test
    void a_signed_out_caller_gets_neither() throws Exception {
        // With a CSRF token, so that only the missing sign-in refuses the call.
        mvc.perform(post(INVITES).with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post(ACCEPT).with(csrf())).andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }
}
