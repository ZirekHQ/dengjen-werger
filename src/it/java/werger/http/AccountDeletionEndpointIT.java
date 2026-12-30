package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.client.RestClient;
import werger.WergerApplication;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.domain.PackEntry;
import werger.domain.SoundClass;

/** Deletes an account through the running application. Only the check of the token's signature is replaced. */
class AccountDeletionEndpointIT {
    /** Reads the token value as the subject, signed in an hour ago. */
    static class UnsignedTokens {
        @Bean
        @Primary
        JwtDecoder unsignedDecoder() {
            Instant signedIn = Instant.now().minus(1, ChronoUnit.HOURS);
            return value -> Jwt.withTokenValue(value)
                    .header("alg", "none")
                    .subject(value)
                    .issuedAt(signedIn)
                    .build();
        }
    }

    /** Stands in for pack publishing and keeps the languages it is asked to publish. */
    static class Published implements Consumer<String> {
        private final List<String> languages = new CopyOnWriteArrayList<>();

        @Override
        public void accept(String language) {
            languages.add(language);
        }
    }

    static class RecordedPublishing {
        @Bean
        @Primary
        Published published() {
            return new Published();
        }
    }

    private ItFixture db;
    private ConfigurableApplicationContext app;
    private RestClient http;

    @BeforeEach
    void start() {
        db = ItFixture.open("account-deletion-endpoint-it");
        app = SpringApplication.run(
                new Class<?>[] {WergerApplication.class, UnsignedTokens.class, RecordedPublishing.class}, new String[] {
                    "--server.port=0",
                    "--werger.auth.supabase-url=https://it.invalid",
                    "--werger.auth.supabase-publishable-key=it"
                });
        http = RestClient.create("http://localhost:" + app.getEnvironment().getProperty("local.server.port"));
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
        }
        if (db != null) {
            db.close();
        }
    }

    private int status(HttpMethod method, String subject) {
        return http.method(method)
                .uri("/me")
                .headers(headers -> headers.setBearerAuth(subject))
                .exchange((_, response) -> response.getStatusCode().value());
    }

    private UUID signUp(String subject) {
        assertThat(status(HttpMethod.GET, subject)).isEqualTo(200);
        UUID id = db.jdbc().queryForObject("select id from users where auth_provider_ref = ?", UUID.class, subject);
        db.remember(id);
        return id;
    }

    private String statusOf(UUID user) {
        return db.jdbc().queryForObject("select status::text from users where id = ?", String.class, user);
    }

    @Test
    void deletingPurgesOnlyTheCallerAndRefusesTheOldSignInAfterwards() {
        String subject = db.newSubject();
        UUID caller = signUp(subject);
        UUID bystander = signUp(db.newSubject());

        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(204);

        assertThat(statusOf(caller)).isEqualTo("deleted");
        assertThat(db.jdbc().queryForObject("select auth_provider_ref from users where id = ?", String.class, caller))
                .isNull();
        assertThat(statusOf(bystander)).isEqualTo("active");
        assertThat(status(HttpMethod.GET, subject)).isEqualTo(401);
        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(401);
    }

    @Test
    void deletingAsksForANewPackOfEachLanguageWithTheCallersEntries() {
        String subject = db.newSubject();
        UUID caller = signUp(subject);
        String language = db.newLanguage();
        PackEntry sound = new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                caller,
                Instant.now(),
                Optional.empty(),
                "a",
                SoundClass.values()[0],
                "av");
        assertThat(new PackEntryRepo(db.jdbc()).insertIfFree(sound)).isTrue();

        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(204);

        assertThat(app.getBean(Published.class).languages).containsExactly(language);
    }

    @Test
    void concurrentDeletionsNeverAnswerWithAServerError() {
        String subject = db.newSubject();
        UUID caller = signUp(subject);

        List<CompletableFuture<Integer>> requests = List.of(
                CompletableFuture.supplyAsync(() -> status(HttpMethod.DELETE, subject)),
                CompletableFuture.supplyAsync(() -> status(HttpMethod.DELETE, subject)),
                CompletableFuture.supplyAsync(() -> status(HttpMethod.DELETE, subject)));

        assertThat(requests.stream().map(CompletableFuture::join)).contains(204).isSubsetOf(204, 401);
        assertThat(statusOf(caller)).isEqualTo("deleted");
    }
}
