package werger.http;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.dengjen.DengjenBaseVoices;
import werger.domain.BaseVoice;
import werger.domain.Role;
import werger.domain.Speech;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.ports.SynthesisError;
import werger.service.EntryError;
import werger.service.HandRuleService;
import werger.service.PackEntryService;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class VolunteerSpeechControllerTest {
    private static final String SUBJECT = "supabase-user-3";
    private static final User ACTIVE = new User(
            UUID.randomUUID(),
            SUBJECT,
            Role.CONTRIBUTOR,
            UserStatus.ACTIVE,
            ZoneId.of("UTC"),
            Optional.empty(),
            Optional.empty(),
            false);
    private static final Speech SPEECH = new Speech(new byte[] {1, 0}, 8000, 1, 2);
    private static final String VOICES = "/languages/kmr/base-voices";
    private static final String VOICE = "/languages/kmr/base-voice";
    private static final String SPEAK = "/languages/kmr/speech";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private PackEntryRepo entries;

    @MockitoBean
    private PackEntryService packEntries;

    @MockitoBean
    private DengjenBaseVoices engine;

    @MockitoBean
    private HandRuleService handRules;

    @BeforeEach
    void signIn() {
        when(signIns.signIn(SUBJECT)).thenReturn(Result.ok(ACTIVE));
        when(entries.hasLanguage("kmr")).thenReturn(true);
        when(entries.baseVoice("kmr")).thenReturn(Optional.of("fa-voice"));
        var farsi = new BaseVoice("fa-voice", "fa_IR", Set.of("ʃ", "c", "a"));
        when(engine.voices()).thenReturn(Result.ok(List.of(farsi)));
        when(engine.voice("fa-voice")).thenReturn(Result.ok(Optional.of(farsi)));
        when(engine.speak("fa-voice", List.of("c", "a"))).thenReturn(Result.ok(SPEECH));
    }

    private static MockHttpServletRequestBuilder signedIn(MockHttpServletRequestBuilder request, String json) {
        return request.with(jwt().jwt(token -> token.subject(SUBJECT)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
    }

    private void engineDown() {
        var down = new SynthesisError.Unavailable("down");
        when(engine.voices()).thenReturn(Result.err(down));
        when(engine.voice("fa-voice")).thenReturn(Result.err(down));
    }

    @Test
    void aFailureElsewhereInTheCatalogueLeavesSpeechWorking() throws Exception {
        when(engine.voices()).thenReturn(Result.err(new SynthesisError.Unavailable("RESOURCE_EXHAUSTED")));

        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"a\"]}")).andExpect(status().isOk());
        mvc.perform(signedIn(get(VOICES), "")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void theVoicesAreListedWithTheirSoundsAndTheSelection() throws Exception {
        mvc.perform(signedIn(get(VOICES), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voices[0].key").value("fa-voice"))
                .andExpect(jsonPath("$.voices[0].language").value("fa_IR"))
                .andExpect(jsonPath("$.voices[0].soundSet[0]").value("a"))
                .andExpect(jsonPath("$.voices[0].soundSet[1]").value("c"))
                .andExpect(jsonPath("$.voices[0].soundSet[2]").value("ʃ"))
                .andExpect(jsonPath("$.voices[0].shared").value(0))
                .andExpect(jsonPath("$.voices[0].total").value(0))
                .andExpect(jsonPath("$.voices[0].selected").value(true))
                .andExpect(jsonPath("$.unavailable").value(nullValue()));
    }

    @Test
    void aStoredVoiceThatCannotBeLoadedIsNamed() throws Exception {
        when(engine.voices()).thenReturn(Result.ok(List.of()));

        mvc.perform(signedIn(get(VOICES), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.voices").isEmpty())
                .andExpect(jsonPath("$.unavailable").value("fa-voice"));
    }

    @Test
    void theVoicesOfAnUnknownLanguageAreNotFound() throws Exception {
        mvc.perform(signedIn(get("/languages/qqq/base-voices"), "")).andExpect(status().isNotFound());
    }

    @Test
    void phonemesAreSpokenAsWav() throws Exception {
        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"a\"]}"))
                .andExpect(status().isOk())
                .andExpect(content().contentType("audio/wav"))
                .andExpect(content().bytes(SPEECH.wav()));
    }

    @Test
    void aGivenVoiceIsHeardAndNothingIsStored() throws Exception {
        var arabic = new BaseVoice("ar-voice", "ar_JO", Set.of("c", "a"));
        when(engine.voice("ar-voice")).thenReturn(Result.ok(Optional.of(arabic)));
        when(engine.speak("ar-voice", List.of("c", "a"))).thenReturn(Result.ok(SPEECH));

        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"a\"],\"voice\":\"ar-voice\"}"))
                .andExpect(status().isOk())
                .andExpect(content().bytes(SPEECH.wav()));

        verify(engine).speak("ar-voice", List.of("c", "a"));
        verify(entries, never()).setBaseVoice(any(), any());
        verifyNoInteractions(packEntries);
    }

    @Test
    void aGivenVoiceThatIsBlankOrUnknownIsUnprocessable() throws Exception {
        for (String key : List.of("removed", "", " ")) {
            when(engine.voice(key)).thenReturn(Result.ok(Optional.empty()));

            mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"a\"],\"voice\":\"" + key + "\"}"))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("unknown-voice"));
        }
        verify(engine, never()).speak(any(), any());
    }

    @Test
    void aNullVoiceMeansTheStoredOne() throws Exception {
        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"a\"],\"voice\":null}"))
                .andExpect(status().isOk());

        verify(engine).speak("fa-voice", List.of("c", "a"));
    }

    @Test
    void anUnknownLanguageIsNotFoundWithAGivenVoiceToo() throws Exception {
        mvc.perform(signedIn(post("/languages/qqq/speech"), "{\"phonemes\":[\"a\"],\"voice\":\"fa-voice\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void phonemeOutsideTheSoundSetIs422AndNamed() throws Exception {
        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"c\",\"q\"]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("unknown-phoneme"))
                .andExpect(jsonPath("$.detail").value("the base voice has no sound \"q\""));
        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"  \",\"a\"]}"))
                .andExpect(status().isUnprocessableContent());
        verify(engine, never()).speak(any(), any());
    }

    @Test
    void emptyPhonemeListIs400() throws Exception {
        for (String body : List.of(
                "{}",
                "{\"phonemes\":null}",
                "{\"phonemes\":[]}",
                "{\"phonemes\":[null]}",
                "{\"phonemes\":[\"a\",\"\"]}",
                "{\"phonemes\":[\" \",\" \"]}",
                "{\"phonemes\":[\"\\u0000\"]}",
                "{\"phonemes\":[\"\\ud800\"]}",
                "{\"phonemes\":[\"" + "a".repeat(TypedText.MAX_KEY + 1) + "\"]}",
                "{\"phonemes\":[" + "\"a\",".repeat(VolunteerSpeechController.MAX_PHONEMES) + "\"a\"]}")) {
            mvc.perform(signedIn(post(SPEAK), body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("invalid-phonemes"));
        }
        verify(engine, never()).speak(any(), any());
    }

    @Test
    void speechWithoutABaseVoiceIsAConflict() throws Exception {
        when(entries.baseVoice("kmr")).thenReturn(Optional.empty());

        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"a\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("no-base-voice"))
                .andExpect(jsonPath("$.detail").value("choose a base voice first"));
    }

    @Test
    void engineDownIs503AndEntriesStillList() throws Exception {
        engineDown();

        mvc.perform(signedIn(post(SPEAK), "{\"phonemes\":[\"a\"]}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("speech-unavailable"));
        mvc.perform(signedIn(get(VOICES), "")).andExpect(status().isServiceUnavailable());
        mvc.perform(signedIn(put(VOICE), "{\"key\":\"fa-voice\"}")).andExpect(status().isServiceUnavailable());
        mvc.perform(signedIn(get("/languages/kmr/entries"), "")).andExpect(status().isOk());
    }

    @Test
    void anInstalledVoiceIsChosen() throws Exception {
        when(packEntries.chooseBaseVoice(ACTIVE, "kmr", "fa-voice")).thenReturn(Result.ok(null));

        mvc.perform(signedIn(put(VOICE), "{\"key\":\"fa-voice\"}")).andExpect(status().isNoContent());
    }

    @Test
    void aKeyThatIsNotInstalledIsUnprocessable() throws Exception {
        for (String body : List.of("{}", "{\"key\":\"removed\"}")) {
            mvc.perform(signedIn(put(VOICE), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("unknown-voice"));
        }
    }

    @Test
    void aRefusedChoiceAnswersAsARefusedEntryDoes() throws Exception {
        when(packEntries.chooseBaseVoice(ACTIVE, "kmr", "fa-voice"))
                .thenReturn(Result.err(new EntryError.NotASpeaker()));

        mvc.perform(signedIn(put(VOICE), "{\"key\":\"fa-voice\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("not-a-speaker"));
    }

    @Test
    void theSpeechCallsNeedSignIn() throws Exception {
        mvc.perform(get(VOICES)).andExpect(status().isUnauthorized());
        // Without a bearer token the CSRF filter refuses a write before authentication is asked for.
        mvc.perform(post(SPEAK)).andExpect(status().isForbidden());
        mvc.perform(put(VOICE)).andExpect(status().isForbidden());
    }
}
