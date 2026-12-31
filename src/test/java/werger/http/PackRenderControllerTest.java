package werger.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.SignInService;

@SpringBootTest
@AutoConfigureMockMvc
class PackRenderControllerTest {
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
    private static final String SOUND =
            "{\"kind\":\"sound\",\"symbol\":\" a \",\"soundClass\":\"VOWEL\",\"exampleWord\":\"av\"}";
    private static final String SPELLING = "{\"kind\":\"spelling\",\"letters\":\"a\",\"sounds\":[\"a\"],"
            + "\"exampleWritten\":\"a\",\"exampleSaid\":[\"a\"]}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private SignInService signIns;

    @MockitoBean
    private PackEntryRepo entries;

    @BeforeEach
    void signedUp() {
        when(signIns.signIn(SUBJECT)).thenReturn(Result.ok(ACTIVE));
    }

    private ResultActions render(String body) throws Exception {
        return mvc.perform(post("/packs/render")
                .with(jwt().jwt(token -> token.subject(SUBJECT)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String pack(String language, String... forms) {
        return "{\"language\":\"" + language + "\",\"entries\":[" + String.join(",", forms) + "]}";
    }

    @Test
    void the_unsaved_entries_come_back_as_pack_text_and_nothing_is_stored() throws Exception {
        String text = render(pack("zxx", SOUND, SPELLING))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(text).contains("language = \"zxx\"", "vowels = [\"a\"]", "match = \"a\"", "licence = \"CC0-1.0\"");
        verifyNoInteractions(entries);
    }

    @Test
    void entries_without_a_kept_spelling_make_no_pack() throws Exception {
        for (String body : new String[] {pack("zxx"), pack("zxx", SOUND), pack("zxx", SPELLING)}) {
            render(body)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("no-spelling"));
        }
    }

    @Test
    void the_entries_that_no_pack_keeps_are_named_by_their_positions() throws Exception {
        String stressed = SOUND.replace("\" a \"", "\"ˈa\"");
        String unknown = SPELLING.replace("\"sounds\":[\"a\"]", "\"sounds\":[\"q\"]");

        render(pack("zxx", SOUND, stressed, unknown))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("no-spelling"))
                .andExpect(jsonPath("$.detail").isNotEmpty())
                .andExpect(jsonPath("$.omitted").value(contains(1, 2)));
    }

    @Test
    void a_code_that_is_not_three_lowercase_letters_is_refused() throws Exception {
        for (String code : new String[] {"ZX", "zxxx", "../"}) {
            render(pack(code, SOUND))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-language"));
        }
        render("{\"entries\":[]}").andExpect(status().isUnprocessableContent());
    }

    @Test
    void the_first_entry_that_could_not_be_saved_is_named_by_its_position() throws Exception {
        String tooLong = SOUND.replace("\"av\"", "\"" + "a".repeat(101) + "\"");

        for (String bad : new String[] {tooLong, "null", "{}"}) {
            render(pack("zxx", SOUND, bad, SPELLING, bad))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("invalid-entry"))
                    .andExpect(jsonPath("$.detail").isNotEmpty())
                    .andExpect(jsonPath("$.entry").value(1));
        }
    }

    @Test
    void a_missing_list_is_refused_without_a_position() throws Exception {
        render("{\"language\":\"zxx\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("invalid-entry"))
                .andExpect(jsonPath("$.entry").doesNotExist());
    }

    @Test
    void more_than_two_thousand_entries_are_refused_without_a_position() throws Exception {
        var most = new ArrayList<>(Collections.nCopies(1999, SOUND));
        most.add(SPELLING);
        render(pack("zxx", most.toArray(String[]::new))).andExpect(status().isOk());
        render(pack("zxx", Collections.nCopies(2001, "null").toArray(String[]::new)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("too-many-entries"))
                .andExpect(jsonPath("$.entry").doesNotExist());
    }

    @Test
    void it_needs_a_signed_in_user() throws Exception {
        mvc.perform(post("/packs/render")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(pack("zxx", SOUND)))
                .andExpect(status().isUnauthorized());
    }
}
