package werger.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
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
import werger.adapters.db.SignInRemovalRepo;
import werger.domain.PackEntry;
import werger.domain.SoundClass;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

/**
 * Deletes an account through the running application. The check of the token's signature and the sign-in provider are
 * replaced.
 */
class AccountDeletionEndpointIT {
    /** Reads the token value as the subject. */
    static class UnsignedTokens {
        @Bean
        @Primary
        JwtDecoder unsignedDecoder() {
            return value -> Jwt.withTokenValue(value)
                    .header("alg", "none")
                    .subject(value)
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

    /** Stands in for the sign-in provider, so that no test reaches Supabase. */
    static class Provider implements SignInRecords {
        private volatile boolean down;

        @Override
        public Result<SignInRecordError, Void> delete(String subject) {
            return down ? Result.err(new SignInRecordError.Unavailable("down")) : Result.ok(null);
        }
    }

    static class FakeProvider {
        @Bean
        @Primary
        Provider provider() {
            return new Provider();
        }
    }

    private ItFixture db;
    private ConfigurableApplicationContext app;
    private RestClient http;

    @BeforeEach
    void start() {
        db = ItFixture.open("account-deletion-endpoint-it");
        startApp();
    }

    private void startApp() {
        app = SpringApplication.run(
                new Class<?>[] {
                    WergerApplication.class, UnsignedTokens.class, RecordedPublishing.class, FakeProvider.class
                },
                new String[] {
                    "--server.port=0",
                    "--werger.auth.supabase-url=https://it-project.supabase.co",
                    "--werger.auth.supabase-publishable-key=it",
                    "--werger.auth.supabase-secret-key=it"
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

    private boolean waiting(String subject) {
        return new SignInRemovalRepo(db.jdbc()).subjects().contains(subject);
    }

    private static boolean soon(BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (!condition.getAsBoolean() && Instant.now().isBefore(deadline)) {
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    @Test
    void deletingPurgesOnlyTheCallerAndRefusesTheSubjectAfterwards() {
        String subject = db.newSubject();
        UUID caller = signUp(subject);
        UUID bystander = signUp(db.newSubject());

        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(204);

        assertThat(statusOf(caller)).isEqualTo("deleted");
        assertThat(db.jdbc().queryForObject("select auth_provider_ref from users where id = ?", String.class, caller))
                .isNull();
        assertThat(waiting(subject)).isFalse();
        assertThat(statusOf(bystander)).isEqualTo("active");
        assertThat(status(HttpMethod.GET, subject)).isEqualTo(401);
        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(401);
    }

    @Test
    void aRecordTheProviderKeepsIsRemovedAfterARestart() throws InterruptedException {
        String subject = db.newSubject();
        signUp(subject);
        app.getBean(Provider.class).down = true;

        assertThat(status(HttpMethod.DELETE, subject)).isEqualTo(202);
        assertThat(waiting(subject)).isTrue();
        assertThat(status(HttpMethod.GET, subject)).isEqualTo(401);
        app.close();
        startApp();

        assertThat(soon(() -> !waiting(subject))).isTrue();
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
