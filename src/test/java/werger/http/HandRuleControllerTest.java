package werger.http;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.AccountGuard;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class HandRuleControllerTest {
    private static final String SUBJECT = "supabase-user-1";
    private static final UUID RULE = UUID.randomUUID();
    private static final String CONFIRM = "/hand-rules/" + RULE + "/confirm";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private HandRuleRepo rules;

    @MockitoBean
    private PackEntryRepo entries;

    @MockitoBean
    private AccountGuard accounts;

    private static User user(Role role, UserStatus status) {
        return new User(
                UUID.randomUUID(), SUBJECT, role, status, ZoneId.of("UTC"), Optional.empty(), Optional.empty(), false);
    }

    private User signedInAs(Role role, UserStatus status) {
        User user = user(role, status);
        when(signIns.signIn(SUBJECT)).thenReturn(Result.ok(user));
        return user;
    }

    private static MockHttpServletRequestBuilder signedIn(MockHttpServletRequestBuilder request) {
        return request.with(jwt().jwt(token -> token.subject(SUBJECT)));
    }

    @BeforeEach
    void runSaves() {
        when(accounts.save(any(), any(), any())).thenAnswer(call -> {
            Supplier<?> work = call.getArgument(2);
            return work.get();
        });
    }

    @Test
    void aMaintainerGetsTheWaitingRulesWithAnExample() throws Exception {
        signedInAs(Role.MAINTAINER, UserStatus.ACTIVE);
        PackEntry sound = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "ʃ",
                SoundClass.CONSONANT,
                "şev");
        when(rules.waiting())
                .thenReturn(List.of(
                        new ListedHandRule(RULE, "kmr", new HandRule.Phoneme("ʃ", SoundClass.CONSONANT)),
                        new ListedHandRule(UUID.randomUUID(), "kmr", new HandRule.Letters("sh", List.of("ʃ")))));
        when(entries.packRows("kmr"))
                .thenReturn(List.of(new PackRow(
                        sound,
                        new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty())));

        mvc.perform(signedIn(get("/hand-rules")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(RULE.toString()))
                .andExpect(jsonPath("$[0].language").value("kmr"))
                .andExpect(jsonPath("$[0].kind").value("sound"))
                .andExpect(jsonPath("$[0].symbol").value("ʃ"))
                .andExpect(jsonPath("$[0].soundClass").value("CONSONANT"))
                .andExpect(jsonPath("$[0].exampleWord").value("şev"))
                .andExpect(jsonPath("$[1].kind").value("spelling"))
                .andExpect(jsonPath("$[1].letters").value("sh"))
                .andExpect(jsonPath("$[1].sounds[0]").value("ʃ"))
                .andExpect(jsonPath("$[1].exampleWritten").isEmpty());
    }

    @Test
    void aSpeakerSeesNoRuleAndConfirmsNone() throws Exception {
        signedInAs(Role.CONTRIBUTOR, UserStatus.ACTIVE);

        for (MockHttpServletRequestBuilder request : List.of(get("/hand-rules"), post(CONFIRM))) {
            mvc.perform(signedIn(request))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("not-a-maintainer"));
        }

        verifyNoInteractions(rules);
    }

    @Test
    void aSuspendedMaintainerIsRefused() throws Exception {
        signedInAs(Role.MAINTAINER, UserStatus.SUSPENDED);

        for (MockHttpServletRequestBuilder request : List.of(get("/hand-rules"), post(CONFIRM))) {
            mvc.perform(signedIn(request)).andExpect(status().isForbidden());
        }

        verifyNoInteractions(rules);
    }

    @Test
    void aConfirmationAnswersNoContentAlsoTheSecondTime() throws Exception {
        User maintainer = signedInAs(Role.MAINTAINER, UserStatus.ACTIVE);
        when(rules.confirm(RULE, maintainer.id())).thenReturn(true);

        mvc.perform(signedIn(post(CONFIRM))).andExpect(status().isNoContent());
        mvc.perform(signedIn(post(CONFIRM))).andExpect(status().isNoContent());
    }

    @Test
    void aConfirmationThatFindsTheRuleLockedSaysToTryAgain() throws Exception {
        signedInAs(Role.MAINTAINER, UserStatus.ACTIVE);
        doThrow(new PessimisticLockingFailureException("locked")).when(accounts).save(any(), any(), any());

        mvc.perform(signedIn(post(CONFIRM)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.detail").value("this rule is being changed; try again"));
    }

    @Test
    void aRuleThatIsGoneIsNotFound() throws Exception {
        signedInAs(Role.MAINTAINER, UserStatus.ACTIVE);

        mvc.perform(signedIn(post(CONFIRM)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not-found"));
    }
}
