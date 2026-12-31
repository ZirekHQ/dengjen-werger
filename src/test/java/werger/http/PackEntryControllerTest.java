package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.HandRule;
import werger.domain.Language;
import werger.domain.ListedLanguage;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.EntryError;
import werger.service.HandRuleService;
import werger.service.PackEntryService;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class PackEntryControllerTest {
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
    private static final PackEntry.Sound SOUND = new PackEntry.Sound(
            UUID.randomUUID(),
            "kmr",
            ACTIVE.id(),
            Instant.parse("2026-12-29T12:00:00Z"),
            Optional.empty(),
            "ʃ",
            SoundClass.CONSONANT,
            "şev");
    private static final String SOUND_JSON =
            "{\"kind\":\"sound\",\"symbol\":\"ʃ\",\"soundClass\":\"CONSONANT\",\"exampleWord\":\"şev\"}";
    private static final String ENTRIES = "/languages/kmr/entries";
    private static final String ENTRY = ENTRIES + "/" + SOUND.id();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private PackEntryRepo entries;

    @MockitoBean
    private PackEntryService service;

    @MockitoBean
    private HandRuleService handRules;

    @BeforeEach
    void signIn() {
        when(signIns.signIn(SUBJECT)).thenReturn(Result.ok(ACTIVE));
        when(entries.find(SOUND.id())).thenReturn(Optional.of(new EntryView(SOUND, PackEntryStatus.PENDING_REVIEW)));
    }

    private static MockHttpServletRequestBuilder signedIn(MockHttpServletRequestBuilder request, String json) {
        return request.with(jwt().jwt(token -> token.subject(SUBJECT)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json);
    }

    @Test
    void aLandedEntryThatOneSpeakerConfirmedIsListedWithTheMark() throws Exception {
        when(service.list("kmr")).thenReturn(List.of(new EntryView(SOUND, PackEntryStatus.LANDED, true)));

        mvc.perform(signedIn(get(ENTRIES), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("landed"))
                .andExpect(jsonPath("$[0].oneSpeaker").value(true));
    }

    @Test
    void theEntriesOfALanguageAreListedWithTheirStatus() throws Exception {
        when(service.list("kmr")).thenReturn(List.of(new EntryView(SOUND, PackEntryStatus.ONE_SPEAKER)));

        mvc.perform(signedIn(get(ENTRIES), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].kind").value("sound"))
                .andExpect(jsonPath("$[0].status").value("one_speaker"))
                .andExpect(jsonPath("$[0].symbol").value("ʃ"))
                .andExpect(jsonPath("$[0].submitter").doesNotExist());
    }

    @Test
    void aLeftOutSpellingNamesTheEntryThatHasItsLine() throws Exception {
        var spelling = new PackEntry.Spelling(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                SOUND.submittedAt(),
                Optional.empty(),
                "k",
                List.of("k"),
                "ka",
                List.of("k"));
        var view =
                new EntryView(spelling, PackEntryStatus.APPROVED).leftOutFor(new EntryView.Holder("<b>kk</b>", "ka"));
        when(service.list("kmr")).thenReturn(List.of(view));

        mvc.perform(signedIn(get(ENTRIES), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].leftOutFor.letters").value("<b>kk</b>"))
                .andExpect(jsonPath("$[0].leftOutFor.exampleWritten").value("ka"));
    }

    @Test
    void aWithdrawalOfAnEntryThatAHandEditedFileHoldsIsAConflict() throws Exception {
        when(service.withdraw(ACTIVE, SOUND.id())).thenReturn(Result.err(new EntryError.HeldByHand()));

        mvc.perform(signedIn(delete(ENTRY), ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("held-by-hand"));
    }

    @Test
    void anEntryWhoseRuleWaitsForAMaintainerIsMarked() throws Exception {
        PackEntry.Sound other = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                ACTIVE.id(),
                SOUND.submittedAt(),
                Optional.empty(),
                "ʒ",
                SoundClass.CONSONANT,
                "jin");
        when(handRules.waitingFor("kmr")).thenReturn(Set.of(HandRule.of(SOUND)));
        when(service.list("kmr"))
                .thenReturn(List.of(
                        new EntryView(SOUND, PackEntryStatus.LANDED), new EntryView(other, PackEntryStatus.LANDED)));
        when(service.nextForReview(ACTIVE, "kmr"))
                .thenReturn(Optional.of(new EntryView(SOUND, PackEntryStatus.PENDING_REVIEW)));
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(get(ENTRIES), ""))
                .andExpect(jsonPath("$[0].waitingForMaintainer").value(true))
                .andExpect(jsonPath("$[1].waitingForMaintainer").value(false));
        mvc.perform(signedIn(get(ENTRIES + "/next"), ""))
                .andExpect(jsonPath("$.waitingForMaintainer").value(true));
        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(jsonPath("$.waitingForMaintainer").value(true));
    }

    @Test
    void onlyTheCallersEntriesAreMarkedAsTheirs() throws Exception {
        var theirs = new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                SOUND.submittedAt(),
                Optional.empty(),
                "ʒ",
                SoundClass.CONSONANT,
                "jin");
        var theirView = new EntryView(theirs, PackEntryStatus.PENDING_REVIEW);
        when(service.list("kmr")).thenReturn(List.of(new EntryView(SOUND, PackEntryStatus.PENDING_REVIEW), theirView));
        when(service.nextForReview(ACTIVE, "kmr")).thenReturn(Optional.of(theirView));
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));
        when(service.replace(eq(ACTIVE), eq(SOUND.id()), any())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(get(ENTRIES), ""))
                .andExpect(jsonPath("$[0].mine").value(true))
                .andExpect(jsonPath("$[1].mine").value(false))
                .andExpect(jsonPath("$[0].submitter").doesNotExist());
        mvc.perform(signedIn(get(ENTRIES + "/next"), ""))
                .andExpect(jsonPath("$.mine").value(false))
                .andExpect(jsonPath("$.submitter").doesNotExist());
        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(jsonPath("$.mine").value(true));
        mvc.perform(signedIn(put(ENTRY), SOUND_JSON))
                .andExpect(jsonPath("$.mine").value(true));
    }

    @Test
    void theNextEntryIsMarkedWhenItIsTheCallers() throws Exception {
        when(service.nextForReview(ACTIVE, "kmr"))
                .thenReturn(Optional.of(new EntryView(SOUND, PackEntryStatus.PENDING_REVIEW)));

        mvc.perform(signedIn(get(ENTRIES + "/next"), ""))
                .andExpect(jsonPath("$.mine").value(true));
    }

    @Test
    void theLanguagesAreListedWithWhetherTheCallerSpeaksThem() throws Exception {
        when(service.languages(ACTIVE))
                .thenReturn(List.of(
                        new ListedLanguage("kmr", "Kurmanji", true), new ListedLanguage("qaa", "Other", false)));

        mvc.perform(signedIn(get("/languages"), ""))
                .andExpect(status().isOk())
                .andExpect(content()
                        .json(
                                "[{\"code\":\"kmr\",\"name\":\"Kurmanji\",\"speaker\":true},"
                                        + "{\"code\":\"qaa\",\"name\":\"Other\",\"speaker\":false}]",
                                JsonCompareMode.STRICT));
    }

    @Test
    void theStoredTermsComeBackAsPutReadsThem() throws Exception {
        for (var stored : Map.of(
                        new Credit.Named("Rojda"), "\"named\",\"creditText\":\"Rojda\"",
                        new Credit.Alias("Zana"), "\"alias\",\"creditText\":\"Zana\"",
                        new Credit.None(), "\"none\",\"creditText\":null")
                .entrySet()) {
            when(service.terms(ACTIVE))
                    .thenReturn(Optional.of(new Contributor(ACTIVE.id(), "my own speech", stored.getKey())));

            mvc.perform(signedIn(get("/volunteer/terms"), ""))
                    .andExpect(status().isOk())
                    .andExpect(content()
                            .json(
                                    "{\"sources\":\"my own speech\",\"credit\":" + stored.getValue() + "}",
                                    JsonCompareMode.STRICT));
        }
    }

    @Test
    void termsNotYetAcceptedAnswerNoContent() throws Exception {
        when(service.terms(ACTIVE)).thenReturn(Optional.empty());

        mvc.perform(signedIn(get("/volunteer/terms"), "")).andExpect(status().isNoContent());
    }

    @Test
    void theListsOfTheSignedInVolunteerNeedSignIn() throws Exception {
        mvc.perform(get("/languages")).andExpect(status().isUnauthorized());
        mvc.perform(get("/volunteer/terms")).andExpect(status().isUnauthorized());
    }

    @Test
    void aSavedEntryAnswersCreated() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("pending_review"))
                .andExpect(jsonPath("$.exampleWord").value("şev"));
    }

    @Test
    void aRefusedEmailAddressIsUnprocessableAndNamed() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.EmailAddress("note")));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("email-address"))
                .andExpect(jsonPath("$.field").value("note"));
    }

    @Test
    void aDirectionMarkInAFieldOfThePackIsRefusedAndNamesTheField() throws Exception {
        String sound = "\"kind\":\"sound\",\"soundClass\":\"CONSONANT\",\"symbol\":\"%s\",\"exampleWord\":\"%s\"";
        String spelling = "\"kind\":\"spelling\",\"letters\":\"%s\",\"sounds\":[\"%s\"],"
                + "\"exampleWritten\":\"%s\",\"exampleSaid\":[\"%s\"]";
        Map<String, String> bodies = Map.of(
                "symbol", sound.formatted("\\u061c", "a"),
                "exampleWord", sound.formatted("a", "a\\u200e"),
                "letters", spelling.formatted("\\u200f", "a", "a", "a"),
                "sounds", spelling.formatted("a", "\\u202a", "a", "a"),
                "exampleWritten", spelling.formatted("a", "a", "\\u202e", "a"),
                "exampleSaid", spelling.formatted("a", "a", "a", "\\u2069"));

        for (var body : bodies.entrySet()) {
            String json = "{" + body.getValue() + "}";
            for (var request : List.of(post(ENTRIES), put(ENTRIES + "/" + UUID.randomUUID()))) {
                mvc.perform(signedIn(request, json))
                        .andExpect(status().isUnprocessableContent())
                        .andExpect(jsonPath("$.error").value("direction-mark"))
                        .andExpect(jsonPath("$.field").value(body.getKey()));
            }
        }
    }

    @Test
    void aNoteMayHoldADirectionMarkAndAWordAZeroWidthNonJoiner() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(
                        post(ENTRIES),
                        "{\"kind\":\"sound\",\"symbol\":\"ʃ\",\"soundClass\":\"CONSONANT\","
                                + "\"exampleWord\":\"a\\u200cb\",\"note\":\"x\\u200f\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void aSpellingBodyBecomesASpellingOfThePathLanguage() throws Exception {
        ArgumentCaptor<PackEntry> draft = ArgumentCaptor.forClass(PackEntry.class);
        when(service.save(eq(ACTIVE), draft.capture())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(
                        post(ENTRIES),
                        "{\"kind\":\"spelling\",\"letters\":\"ş\",\"sounds\":[\"ʃ\"],"
                                + "\"exampleWritten\":\"şev\",\"exampleSaid\":[\"ʃ\",\"ɛ\",\"v\"],\"note\":\" \"}"))
                .andExpect(status().isCreated());

        assertThat(draft.getValue()).isInstanceOfSatisfying(PackEntry.Spelling.class, spelling -> {
            assertThat(spelling.language()).isEqualTo("kmr");
            assertThat(spelling.sounds()).containsExactly("ʃ");
            assertThat(spelling.note()).isEmpty();
        });
    }

    @Test
    void anIncompleteEntryIsUnprocessable() throws Exception {
        for (String body : List.of(
                "{}",
                "{\"kind\":\"sound\",\"symbol\":\"ʃ\"}",
                "{\"kind\":\"spelling\",\"letters\":\"ş\",\"sounds\":[null],\"exampleWritten\":\"şev\","
                        + "\"exampleSaid\":[\"ʃ\"]}")) {
            mvc.perform(signedIn(post(ENTRIES), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-entry"));
        }
    }

    @Test
    void aSecondEntryForTheSameKeyIsAConflict() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.Conflict()));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"));
    }

    @Test
    void savingWithoutTermsIsForbidden() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.TermsMissing()));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("terms-missing"));
    }

    @Test
    void aChangeAnswersCreatedWithTheNewEntry() throws Exception {
        when(service.replace(eq(ACTIVE), eq(SOUND.id()), any())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(put(ENTRY), SOUND_JSON)).andExpect(status().isCreated());
    }

    @Test
    void changingAnUnknownEntryIsNotFound() throws Exception {
        when(service.replace(eq(ACTIVE), eq(SOUND.id()), any())).thenReturn(Result.err(new EntryError.NotFound()));

        mvc.perform(signedIn(put(ENTRY), SOUND_JSON))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not-found"));
    }

    @Test
    void aWithdrawalAnswersNoContent() throws Exception {
        when(service.withdraw(ACTIVE, SOUND.id())).thenReturn(Result.ok(null));

        mvc.perform(signedIn(delete(ENTRY), "")).andExpect(status().isNoContent());
    }

    @Test
    void withdrawingAnotherSpeakersEntryIsForbidden() throws Exception {
        when(service.withdraw(ACTIVE, SOUND.id())).thenReturn(Result.err(new EntryError.NotYours()));

        mvc.perform(signedIn(delete(ENTRY), ""))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("not-yours"));
    }

    @Test
    void aWithdrawalThatCannotBeCheckedAgainstEdengAsksToTryAgain() throws Exception {
        when(service.withdraw(ACTIVE, SOUND.id())).thenReturn(Result.err(new EntryError.PackUnchecked()));

        mvc.perform(signedIn(delete(ENTRY), ""))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("pack-unchecked"))
                .andExpect(
                        jsonPath("$.detail")
                                .value(
                                        "eDeng could not be fully checked for a merge, so the entry was not withdrawn; try again"));
    }

    @Test
    void withdrawingThroughAnotherLanguageIsNotFound() throws Exception {
        mvc.perform(signedIn(delete("/languages/abc/entries/" + SOUND.id()), ""))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not-found"));
    }

    @Test
    void aNewLanguageAnswersCreated() throws Exception {
        Language language = new Language("qaa", "Example");
        when(service.addLanguage(ACTIVE, language)).thenReturn(Result.ok(language));

        mvc.perform(signedIn(post("/languages"), "{\"code\":\"qaa\",\"name\":\" Example \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("qaa"));
    }

    @Test
    void anExistingLanguageCodeIsAConflict() throws Exception {
        when(service.addLanguage(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.Conflict()));

        mvc.perform(signedIn(post("/languages"), "{\"code\":\"kmr\",\"name\":\"Kurmanji\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("language-exists"));
    }

    @Test
    void aLanguageNameWithAnEmailAddressIsUnprocessable() throws Exception {
        when(service.addLanguage(ACTIVE, new Language("qaa", "me@example.org")))
                .thenReturn(Result.err(new EntryError.EmailAddress("name")));

        mvc.perform(signedIn(post("/languages"), "{\"code\":\"qaa\",\"name\":\"me@example.org\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("email-address"));
    }

    @Test
    void aLanguageNeedsAThreeLetterCodeAndAName() throws Exception {
        for (String body : List.of("{}", "{\"code\":\"KM\",\"name\":\"x\"}", "{\"code\":\"qaa\",\"name\":\" \"}")) {
            mvc.perform(signedIn(post("/languages"), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-language"));
        }
    }

    @Test
    void termsOfAnAccountPurgedMeanwhileAreForbidden() throws Exception {
        when(service.acceptTerms(ACTIVE, "my own speech", new Credit.None()))
                .thenReturn(Result.err(new EntryError.NotActive()));

        mvc.perform(signedIn(put("/volunteer/terms"), "{\"sources\":\"my own speech\",\"credit\":\"none\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("not-active"))
                .andExpect(jsonPath("$.detail").value("account is no longer active"));
    }

    @Test
    void theTermsAreStoredWithTheCreditChoice() throws Exception {
        when(service.acceptTerms(ACTIVE, "my own speech", new Credit.Alias("Zana")))
                .thenReturn(Result.ok(null));

        mvc.perform(signedIn(
                        put("/volunteer/terms"),
                        "{\"sources\":\"my own speech\",\"credit\":\"alias\",\"creditText\":\"Zana\"}"))
                .andExpect(status().isNoContent());

        verify(service).acceptTerms(ACTIVE, "my own speech", new Credit.Alias("Zana"));
    }

    @Test
    void textWithANulCharacterIsUnprocessable() throws Exception {
        String nul = "\\u0000";
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));
        when(service.addLanguage(eq(ACTIVE), any())).thenReturn(Result.ok(new Language("qaa", "x")));

        for (String body : List.of(
                SOUND_JSON.replace("şev", "ş" + nul),
                SOUND_JSON.replace("}", ",\"note\":\"a" + nul + "\"}"),
                "{\"kind\":\"spelling\",\"letters\":\"ş\",\"sounds\":[\"ʃ" + nul + "\"],"
                        + "\"exampleWritten\":\"şev\",\"exampleSaid\":[\"ʃ\"]}")) {
            mvc.perform(signedIn(post(ENTRIES), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-entry"));
        }
        mvc.perform(signedIn(post("/languages"), "{\"code\":\"qaa\",\"name\":\"x" + nul + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("invalid-language"));
        for (String body : List.of(
                "{\"sources\":\"me" + nul + "\",\"credit\":\"none\"}",
                "{\"sources\":\"me\",\"credit\":\"named\",\"creditText\":\"x" + nul + "\"}")) {
            mvc.perform(signedIn(put("/volunteer/terms"), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-terms"));
        }
    }

    @Test
    void aStrangerToALanguageIsForbidden() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.NotASpeaker()));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("not-a-speaker"));
    }

    @Test
    void theNextEntryToReviewIsShown() throws Exception {
        when(service.nextForReview(ACTIVE, "kmr"))
                .thenReturn(Optional.of(new EntryView(SOUND, PackEntryStatus.PENDING_REVIEW)));

        mvc.perform(signedIn(get(ENTRIES + "/next"), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(SOUND.id().toString()))
                .andExpect(jsonPath("$.submitter").doesNotExist());
    }

    @Test
    void nothingLeftToReviewAnswersNoContent() throws Exception {
        when(service.nextForReview(ACTIVE, "kmr")).thenReturn(Optional.empty());

        mvc.perform(signedIn(get(ENTRIES + "/next"), "")).andExpect(status().isNoContent());
    }

    @Test
    void aVerdictAnswersNoContentAndCarriesTheComment() throws Exception {
        when(service.review(ACTIVE, SOUND.id(), ReviewVerdict.REJECTED, Optional.of("no")))
                .thenReturn(Result.ok(PackEntryStatus.REJECTED));

        mvc.perform(signedIn(post(ENTRY + "/review"), "{\"verdict\":\"REJECTED\",\"comment\":\" no \"}"))
                .andExpect(status().isNoContent());
    }

    @Test
    void aBlankCommentCountsAsNone() throws Exception {
        when(service.review(ACTIVE, SOUND.id(), ReviewVerdict.APPROVED, Optional.empty()))
                .thenReturn(Result.ok(PackEntryStatus.APPROVED));

        mvc.perform(signedIn(post(ENTRY + "/review"), "{\"verdict\":\"APPROVED\",\"comment\":\" \"}"))
                .andExpect(status().isNoContent());
    }

    @Test
    void anUnusableVerdictIsUnprocessable() throws Exception {
        for (String body : List.of(
                "{}",
                "{\"verdict\":\"APPROVED\",\"comment\":\"" + "a".repeat(2001) + "\"}",
                "{\"verdict\":\"APPROVED\",\"comment\":\"a\\u0000\"}")) {
            mvc.perform(signedIn(post(ENTRY + "/review"), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-review"));
        }
    }

    @Test
    void refusedReviewsSayWhy() throws Exception {
        UUID holder = UUID.randomUUID();
        Map<EntryError, String> errors = Map.of(
                new EntryError.OwnEntry(), "own-entry",
                new EntryError.NotASpeaker(), "not-a-speaker",
                new EntryError.Conflict(), "conflict",
                new EntryError.KeyTaken(holder), "key-taken");
        for (var refusal : errors.entrySet()) {
            when(service.review(eq(ACTIVE), eq(SOUND.id()), any(), any())).thenReturn(Result.err(refusal.getKey()));

            mvc.perform(signedIn(post(ENTRY + "/review"), "{\"verdict\":\"APPROVED\"}"))
                    .andExpect(jsonPath("$.error").value(refusal.getValue()));
        }
    }

    @Test
    void anOverrideAnswersNoContent() throws Exception {
        when(service.override(ACTIVE, SOUND.id())).thenReturn(Result.ok(PackEntryStatus.ONE_SPEAKER));

        mvc.perform(signedIn(post(ENTRY + "/override"), "")).andExpect(status().isNoContent());
    }

    @Test
    void anOverrideByOthersIsForbidden() throws Exception {
        when(service.override(ACTIVE, SOUND.id())).thenReturn(Result.err(new EntryError.NotMaintainer()));

        mvc.perform(signedIn(post(ENTRY + "/override"), ""))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("not-a-maintainer"));
    }

    @Test
    void anOverrideOfARejectedEntrySaysWhy() throws Exception {
        when(service.override(ACTIVE, SOUND.id())).thenReturn(Result.err(new EntryError.RejectedBySpeaker()));

        mvc.perform(signedIn(post(ENTRY + "/override"), ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("rejected-by-speaker"))
                .andExpect(jsonPath("$.detail")
                        .value("a speaker rejected this entry; a maintainer can save a corrected one"));
    }

    @Test
    void reviewingThroughAnotherLanguageIsNotFound() throws Exception {
        String elsewhere = "/languages/abc/entries/" + SOUND.id();
        for (var request : List.of(
                signedIn(post(elsewhere + "/review"), "{\"verdict\":\"APPROVED\"}"),
                signedIn(post(elsewhere + "/override"), ""))) {
            mvc.perform(request)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error").value("not-found"));
        }
    }

    private static String json(String text) {
        return "\"" + text + "\"";
    }

    private static String list(int size, String element) {
        return String.join(",", Collections.nCopies(size, json(element))).transform(all -> "[" + all + "]");
    }

    private static String sound(String symbol, String exampleWord, String note) {
        return "{\"kind\":\"sound\",\"soundClass\":\"VOWEL\",\"symbol\":" + json(symbol) + ",\"exampleWord\":"
                + json(exampleWord) + ",\"note\":" + json(note) + "}";
    }

    private static String spelling(String letters, String sounds, String exampleWritten, String exampleSaid) {
        return "{\"kind\":\"spelling\",\"letters\":" + json(letters) + ",\"sounds\":" + sounds + ",\"exampleWritten\":"
                + json(exampleWritten) + ",\"exampleSaid\":" + exampleSaid + "}";
    }

    @Test
    void anAccountDeletedDuringTheRequestIsToldToSignInAgain() throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.AccountDeleted()));
        when(service.addLanguage(eq(ACTIVE), any())).thenReturn(Result.err(new EntryError.AccountDeleted()));

        mvc.perform(signedIn(post(ENTRIES), SOUND_JSON)).andExpect(status().isUnauthorized());
        mvc.perform(signedIn(post("/languages"), "{\"code\":\"qaa\",\"name\":\"x\"}"))
                .andExpect(status().isUnauthorized());
    }

    private void expectEntry(String body, HttpStatus expected) throws Exception {
        when(service.save(eq(ACTIVE), any())).thenReturn(Result.ok(SOUND));
        mvc.perform(signedIn(post(ENTRIES), body)).andExpect(status().is(expected.value()));
    }

    private void expectLanguage(String name, HttpStatus expected) throws Exception {
        when(service.addLanguage(eq(ACTIVE), any())).thenReturn(Result.ok(new Language("qaa", "x")));
        mvc.perform(signedIn(post("/languages"), "{\"code\":\"qaa\",\"name\":" + json(name) + "}"))
                .andExpect(status().is(expected.value()));
    }

    private void expectTerms(String sources, String creditText, HttpStatus expected) throws Exception {
        String body =
                "{\"credit\":\"named\",\"sources\":" + json(sources) + ",\"creditText\":" + json(creditText) + "}";
        mvc.perform(signedIn(put("/volunteer/terms"), body)).andExpect(status().is(expected.value()));
    }

    @Test
    void entryTextsAndListsHaveLimits() throws Exception {
        String key = "a".repeat(32);
        String word = "a".repeat(100);
        String note = "a".repeat(2000);
        String one = list(1, "a");
        String most = list(32, "a");

        expectEntry(sound(key, word, note), HttpStatus.CREATED);
        expectEntry(sound(key + "a", word, note), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(sound(key, word + "a", note), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(sound(key, word, note + "a"), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling(key, list(32, key), word, list(32, word)), HttpStatus.CREATED);
        expectEntry(spelling(key + "a", one, "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling("a", list(1, key + "a"), "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling("a", list(33, "a"), "a", most), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling("a", one, word + "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling("a", one, "a", list(1, word + "a")), HttpStatus.UNPROCESSABLE_CONTENT);
        expectEntry(spelling("a", most, "a", list(33, "a")), HttpStatus.UNPROCESSABLE_CONTENT);
        // A character outside the basic plane counts once.
        expectEntry(sound("\ud835\udc4e".repeat(32), "a", ""), HttpStatus.CREATED);
    }

    // U+0958 is one code point that NFC, the stored form, writes as the two in STORED_QA.
    private static final String TYPED_QA = "\u0958";

    private static final String STORED_QA = "\u0915\u093c";

    @Test
    void aTextAcceptedOnCreationIsAcceptedAgainAsStored() throws Exception {
        when(service.replace(eq(ACTIVE), eq(SOUND.id()), any())).thenReturn(Result.ok(SOUND));

        for (BiFunction<String, String, String> body : entryFields()) {
            expectEntry(body.apply(TYPED_QA, "key"), HttpStatus.CREATED);
            mvc.perform(signedIn(put(ENTRIES + "/" + SOUND.id()), body.apply(STORED_QA, "key")))
                    .andExpect(status().isCreated());
        }
    }

    @Test
    void aTextWhoseStoredFormIsOverTheLimitIsRefused() throws Exception {
        for (BiFunction<String, String, String> body : entryFields()) {
            expectEntry(body.apply(TYPED_QA, "over"), HttpStatus.UNPROCESSABLE_CONTENT);
        }
    }

    @Test
    void aDecomposedTextWhoseStoredFormFitsIsAccepted() throws Exception {
        for (BiFunction<String, String, String> body : entryFields()) {
            expectEntry(body.apply("e\u0302", "full"), HttpStatus.CREATED);
        }
    }

    /**
     * One body for each text field the service normalizes. The first argument is repeated: to half the limit for
     * "key", one repeat more for "over", and to the whole limit for "full".
     */
    private static List<BiFunction<String, String, String>> entryFields() {
        String one = list(1, "a");
        return List.of(
                (unit, size) -> sound(repeated(unit, size, 32), "a", ""),
                (unit, size) -> sound("a", repeated(unit, size, 100), ""),
                (unit, size) -> spelling(repeated(unit, size, 32), one, "a", one),
                (unit, size) -> spelling("a", list(1, repeated(unit, size, 32)), "a", one),
                (unit, size) -> spelling("a", one, repeated(unit, size, 100), one),
                (unit, size) -> spelling("a", one, "a", list(1, repeated(unit, size, 100))));
    }

    private static String repeated(String unit, String size, int limit) {
        return unit.repeat(
                switch (size) {
                    case "key" -> limit / 2;
                    case "over" -> limit / 2 + 1;
                    default -> limit;
                });
    }

    @Test
    void termsAndLanguageNamesHaveLimits() throws Exception {
        String sources = "a".repeat(2000);
        String name = "a".repeat(100);
        when(service.acceptTerms(ACTIVE, sources, new Credit.Named(name))).thenReturn(Result.ok(null));

        expectTerms(sources, name, HttpStatus.NO_CONTENT);
        expectTerms(sources + "a", name, HttpStatus.UNPROCESSABLE_CONTENT);
        expectTerms(sources, name + "a", HttpStatus.UNPROCESSABLE_CONTENT);
        expectLanguage(name, HttpStatus.CREATED);
        expectLanguage(name + "a", HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void unpairedSurrogatesControlCharactersAndBlankTextsAreUnprocessable() throws Exception {
        String one = list(1, "a");
        for (String bad : List.of("a\\ud800", "a\\udc00", "\\u00a0", "\\u0085", "\\u2007\\u202f")) {
            expectEntry(sound(bad, "a", ""), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(sound("a", bad, ""), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", list(1, bad), "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", one, "a", list(1, bad)), HttpStatus.UNPROCESSABLE_CONTENT);
            expectTerms(bad, "a", HttpStatus.UNPROCESSABLE_CONTENT);
            expectTerms("a", bad, HttpStatus.UNPROCESSABLE_CONTENT);
            expectLanguage(bad, HttpStatus.UNPROCESSABLE_CONTENT);
        }
        for (String control : List.of("a\\tb", "a\\nb", "a\\u0085b", "a\\u007f")) {
            expectEntry(sound(control, "a", ""), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling(control, one, "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", list(1, control), "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
        }
        expectEntry(sound("a", "a", "line one\\nline two"), HttpStatus.CREATED);
        expectEntry(sound("a", "a", "a\\ud800"), HttpStatus.UNPROCESSABLE_CONTENT);
    }

    @Test
    void textsOfInformationSeparatorsAreBlankInEveryField() throws Exception {
        String one = list(1, "a");
        for (String bad :
                List.of("\\u001c", "\\u001d", "\\u001e", "\\u001f", "\\u001c\\u00a0", "\\u00a0\\u001f\\u001d")) {
            expectEntry(sound(bad, "a", ""), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(sound("a", bad, ""), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling(bad, one, "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", list(1, bad), "a", one), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", one, bad, one), HttpStatus.UNPROCESSABLE_CONTENT);
            expectEntry(spelling("a", one, "a", list(1, bad)), HttpStatus.UNPROCESSABLE_CONTENT);
            expectTerms(bad, "a", HttpStatus.UNPROCESSABLE_CONTENT);
            expectTerms("a", bad, HttpStatus.UNPROCESSABLE_CONTENT);
            expectLanguage(bad, HttpStatus.UNPROCESSABLE_CONTENT);
        }
    }

    @Test
    void aBlankNoteIsNoNote() throws Exception {
        ArgumentCaptor<PackEntry> draft = ArgumentCaptor.forClass(PackEntry.class);
        when(service.save(eq(ACTIVE), draft.capture())).thenReturn(Result.ok(SOUND));

        mvc.perform(signedIn(post(ENTRIES), sound("a", "a", "\\u001c\\u00a0\\u001f")))
                .andExpect(status().isCreated());

        assertThat(draft.getValue().note()).isEmpty();
    }

    @Test
    void anExampleSoundHoldsNoControlCharacter() throws Exception {
        for (String control : List.of("a\\tb", "a\\nb", "a\\u007f")) {
            expectEntry(spelling("a", list(1, "a"), "a", list(1, control)), HttpStatus.UNPROCESSABLE_CONTENT);
        }
    }

    @Test
    void termsNeedSourcesAndAUsableCredit() throws Exception {
        for (String body : List.of(
                "{}",
                "{\"sources\":\" \",\"credit\":\"none\"}",
                "{\"sources\":\"me\",\"credit\":\"named\"}",
                "{\"sources\":\"me\",\"credit\":\"other\",\"creditText\":\"x\"}")) {
            mvc.perform(signedIn(put("/volunteer/terms"), body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-terms"));
        }
    }
}
