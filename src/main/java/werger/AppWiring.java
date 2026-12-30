package werger;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import werger.adapters.HttpTimeouts;
import werger.adapters.db.AdvisoryPackLock;
import werger.adapters.db.Db;
import werger.adapters.db.DbConfig;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.PronunciationFixRepo;
import werger.adapters.db.SignInRemovalRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.adapters.dengjen.DengjenBaseVoices;
import werger.adapters.dengjen.DengjenGrpcSynthesizer;
import werger.adapters.dengjen.EngineAuth;
import werger.adapters.github.GitHubAppToken;
import werger.adapters.github.GitHubClient;
import werger.adapters.github.GitHubPackTarget;
import werger.adapters.supabase.SupabaseAdmin;
import werger.http.SupabaseAuth;
import werger.ports.SignInRecords;
import werger.ports.SpeechSynthesizer;
import werger.service.AccountDeletionService;
import werger.service.AccountGuard;
import werger.service.BaseVoiceService;
import werger.service.HandRuleService;
import werger.service.InviteService;
import werger.service.ListeningService;
import werger.service.PackEntryService;
import werger.service.PackPublisher;
import werger.service.PackPublishing;
import werger.service.PronunciationFixService;
import werger.service.SignInRemoval;
import werger.service.SignInService;

/** The one place that picks concrete adapters for the services the HTTP layer calls. */
@Configuration
public class AppWiring {
    private static final Logger LOG = LoggerFactory.getLogger(AppWiring.class);

    /**
     * The database pool, configured from {@code DB_*} settings.
     *
     * @param environment Spring's view of environment variables and properties
     * @return the pool, closed by Spring on shutdown
     */
    @Bean(destroyMethod = "close")
    HikariDataSource dataSource(Environment environment) {
        return Db.lazyPooled(DbConfig.fromEnv(name -> Optional.ofNullable(environment.getProperty(name))));
    }

    /**
     * JDBC access over the pool.
     *
     * @param pool the database pool
     * @return the template
     */
    @Bean
    JdbcTemplate jdbcTemplate(HikariDataSource pool) {
        return new JdbcTemplate(pool);
    }

    /**
     * Transactions over the pool.
     *
     * @param pool the database pool
     * @return the template
     */
    @Bean
    TransactionTemplate transactionTemplate(HikariDataSource pool) {
        return new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    /**
     * The wall clock, in UTC.
     *
     * @return the clock
     */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Users by sign-in subject.
     *
     * @param jdbc JDBC access
     * @return the repository
     */
    @Bean
    UserRepo userRepo(JdbcTemplate jdbc) {
        return new UserRepo(jdbc);
    }

    /**
     * Matching verified sign-ins to accounts.
     *
     * @param users the user repository
     * @param transactions transactions over the pool
     * @return the service
     */
    @Bean
    SignInService signInService(UserRepo users, TransactionTemplate transactions) {
        return new SignInService(users, transactions);
    }

    /**
     * Keeps a volunteer's save and a deletion of their account apart.
     *
     * @param users the user repository
     * @param transactions transactions over the pool
     * @return the guard
     */
    @Bean
    AccountGuard accountGuard(UserRepo users, TransactionTemplate transactions) {
        return new AccountGuard(users, transactions);
    }

    /**
     * Leased translation work.
     *
     * @param jdbc JDBC access
     * @return the repository
     */
    @Bean
    WorkItemRepo workItemRepo(JdbcTemplate jdbc) {
        return new WorkItemRepo(jdbc);
    }

    /**
     * Deleting a volunteer's account.
     *
     * @param users the user repository
     * @param workItems holds the unfinished work to release
     * @param transactions transactions over the pool
     * @param entries the pack entry repository
     * @param packPublishing hears each language the person has pack entries in
     * @param signInRemoval deletes the sign-in record
     * @return the service
     */
    @Bean
    AccountDeletionService accountDeletionService(
            UserRepo users,
            WorkItemRepo workItems,
            TransactionTemplate transactions,
            PackEntryRepo entries,
            Consumer<String> packPublishing,
            SignInRemoval signInRemoval) {
        return new AccountDeletionService(
                users, workItems, transactions, entries, packPublishing, signInRemoval::remove);
    }

    /**
     * The sign-in records at Supabase Auth.
     *
     * @param projectUrl the Supabase project URL
     * @param secretKey the project's secret key, which bypasses row level security
     * @return the client, with timeouts short enough to wait for within a request
     */
    @Bean
    SignInRecords signInRecords(
            @Value("${werger.auth.supabase-url}") String projectUrl,
            @Value("${werger.auth.supabase-secret-key}") String secretKey) {
        RestClient.Builder http =
                HttpTimeouts.apply(RestClient.builder(), Duration.ofSeconds(2), Duration.ofSeconds(3));
        return new SupabaseAdmin(http, SupabaseAuth.projectUrl(projectUrl), secretKey);
    }

    /**
     * Deleting sign-in records, again and again until each is gone.
     *
     * @param records the provider's records
     * @param jdbc JDBC access
     * @return the service, closed by Spring on shutdown
     */
    @Bean
    SignInRemoval signInRemoval(SignInRecords records, JdbcTemplate jdbc) {
        return new SignInRemoval(records, new SignInRemovalRepo(jdbc));
    }

    /**
     * Tries on start every record still waiting, because a shutdown drops the retries.
     *
     * @param signInRemoval deletes sign-in records
     * @return the runner, which does not wait for the deletions
     */
    @Bean
    ApplicationRunner signInRemovalCatchUp(SignInRemoval signInRemoval) {
        return _ -> signInRemoval.catchUp();
    }

    /**
     * Pronunciation fixes and their reviews.
     *
     * @param jdbc JDBC access
     * @return the repository
     */
    @Bean
    PronunciationFixRepo pronunciationFixRepo(JdbcTemplate jdbc) {
        return new PronunciationFixRepo(jdbc);
    }

    /**
     * Submitting and reviewing pronunciation fixes.
     *
     * @param fixes the fix repository
     * @param accounts keeps saves and account deletions apart
     * @param clock the wall clock
     * @return the service
     */
    @Bean
    PronunciationFixService pronunciationFixService(PronunciationFixRepo fixes, AccountGuard accounts, Clock clock) {
        return new PronunciationFixService(fixes, accounts, clock);
    }

    /**
     * Pack entries, their languages and volunteer terms.
     *
     * @param jdbc JDBC access
     * @return the repository
     */
    @Bean
    PackEntryRepo packEntryRepo(JdbcTemplate jdbc) {
        return new PackEntryRepo(jdbc);
    }

    /**
     * The rules a maintainer adds to eDeng by hand.
     *
     * @param jdbc the pooled database access
     * @return the repository
     */
    @Bean
    HandRuleRepo handRuleRepo(JdbcTemplate jdbc) {
        return new HandRuleRepo(jdbc);
    }

    /**
     * Listing and confirming the rules to add by hand.
     *
     * @param rules the rule repository
     * @param entries the entry repository
     * @param accounts keeps confirmations and account deletions apart
     * @return the service
     */
    @Bean
    HandRuleService handRuleService(HandRuleRepo rules, PackEntryRepo entries, AccountGuard accounts) {
        return new HandRuleService(rules, entries, accounts);
    }

    /**
     * Saving, changing and withdrawing pack entries.
     *
     * @param entries the entry repository
     * @param accounts keeps saves and account deletions apart
     * @param clock the wall clock
     * @param packPublishing hears the language of each change to an entry that can alter its pack
     * @return the service
     */
    @Bean
    PackEntryService packEntryService(
            PackEntryRepo entries, AccountGuard accounts, Clock clock, Consumer<String> packPublishing) {
        return new PackEntryService(entries, accounts, clock, packPublishing);
    }

    /**
     * Sends a language's pack to eDeng as a pull request, in the background, signed by the GitHub App. Without all of
     * the App's settings nothing is published.
     *
     * @param entries the entry repository
     * @param handRules the rules a run lists for a maintainer
     * @param transactions transactions over the pool
     * @param pool the database pool, which gives the publish lock its connection
     * @param clock the wall clock
     * @param appId the GitHub App's id
     * @param installationId the id of its installation on the organization
     * @param privateKey its private key in PEM form
     * @return what takes the language to publish
     */
    @Bean
    Consumer<String> packPublishing(
            PackEntryRepo entries,
            HandRuleRepo handRules,
            TransactionTemplate transactions,
            HikariDataSource pool,
            Clock clock,
            @Value("${werger.github.app-id}") String appId,
            @Value("${werger.github.installation-id}") String installationId,
            @Value("${werger.github.private-key}") String privateKey) {
        if (Stream.of(appId, installationId, privateKey).anyMatch(String::isBlank)) {
            LOG.info("GitHub App settings are missing, so no language pack is published");
            return language -> {};
        }
        RestClient http = HttpTimeouts.apply(RestClient.builder()).build();
        GitHubAppToken token = new GitHubAppToken(http, appId, Long.parseLong(installationId), privateKey, clock);
        GitHubPackTarget target = new GitHubPackTarget(new GitHubClient(http, token, "ZirekHQ", "eDeng"), "main");
        AdvisoryPackLock lock = new AdvisoryPackLock(pool, Duration.ofSeconds(30));
        return new PackPublishing(new PackPublisher(entries, handRules, target, transactions, lock)::publish);
    }

    /**
     * Asks on start for a run of each language with entries, because a shutdown drops the runs that were waiting.
     *
     * @param entries the stored entries
     * @param packPublishing what takes the language to publish
     * @return the runner, which does not wait for the runs
     */
    @Bean
    ApplicationRunner packCatchUp(PackEntryRepo entries, Consumer<String> packPublishing) {
        return _ -> {
            if (packPublishing instanceof PackPublishing publishing) {
                publishing.catchUp(entries::languagesWithEntries);
            }
        };
    }

    /**
     * Invitation links.
     *
     * @param jdbc JDBC access
     * @return the repository
     */
    @Bean
    InviteRepo inviteRepo(JdbcTemplate jdbc) {
        return new InviteRepo(jdbc);
    }

    /**
     * Making and accepting invitation links.
     *
     * @param invites the invite repository
     * @param entries holds the speakers of each language
     * @param accounts keeps saves and account deletions apart
     * @param clock the wall clock
     * @param baseUrl the address of the site, which starts every link
     * @return the service
     */
    @Bean
    InviteService inviteService(
            InviteRepo invites,
            PackEntryRepo entries,
            AccountGuard accounts,
            Clock clock,
            @Value("${werger.site.base-url}") String baseUrl) {
        return new InviteService(invites, entries, accounts, clock, baseUrl);
    }

    /**
     * The connection to the {@code dengjen-tts-grpc} server, which listens on loopback only, so it runs beside Werger.
     * Nothing connects until the first call.
     *
     * @param target the server's {@code host:port}
     * @param authToken the server's access token; blank when the server asks for none
     * @return the channel, shut down by Spring on exit
     */
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel dengjenChannel(
            @Value("${werger.speech.grpc-target}") String target,
            @Value("${werger.speech.auth-token}") String authToken) {
        return ManagedChannelBuilder.forTarget(target)
                .usePlaintext()
                .intercept(new EngineAuth(authToken))
                .build();
    }

    /**
     * The voice volunteers are correcting.
     *
     * @param channel the connection to the engine
     * @param voiceConfig the voice config path as the engine sees it; blank leaves speech unavailable
     * @param deadline how long one call may take
     * @return the synthesizer
     */
    @Bean
    SpeechSynthesizer speechSynthesizer(
            ManagedChannel channel,
            @Value("${werger.speech.voice-config}") String voiceConfig,
            @Value("${werger.speech.deadline}") Duration deadline) {
        return new DengjenGrpcSynthesizer(channel, voiceConfig, deadline);
    }

    /**
     * The installed voices that stand in for a language without one.
     *
     * @param channel the connection to the engine
     * @param voicesDir the engine's voice directory; blank leaves base voices unavailable
     * @param deadline how long one call may take
     * @return the voices
     */
    @Bean
    DengjenBaseVoices dengjenBaseVoices(
            ManagedChannel channel,
            @Value("${werger.speech.voices-dir}") String voicesDir,
            @Value("${werger.speech.deadline}") Duration deadline) {
        return new DengjenBaseVoices(channel, voicesDir, deadline);
    }

    @Bean
    BaseVoiceService baseVoiceService(PackEntryRepo entries, PackEntryService packEntries, DengjenBaseVoices voices) {
        return new BaseVoiceService(entries, packEntries, voices, voices);
    }

    /**
     * The test sentences and their audio.
     *
     * @param synthesizer the engine
     * @return the service
     */
    @Bean
    ListeningService listeningService(SpeechSynthesizer synthesizer) {
        return new ListeningService(synthesizer);
    }
}
