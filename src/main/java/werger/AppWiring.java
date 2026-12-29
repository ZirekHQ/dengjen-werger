package werger;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.Db;
import werger.adapters.db.DbConfig;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.PronunciationFixRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.dengjen.DengjenGrpcSynthesizer;
import werger.ports.SpeechSynthesizer;
import werger.service.InviteService;
import werger.service.ListeningService;
import werger.service.PackEntryService;
import werger.service.PronunciationFixService;

/** The one place that picks concrete adapters for the services the HTTP layer calls. */
@Configuration
public class AppWiring {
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
     * @param transactions transactions over the pool
     * @param clock the wall clock
     * @return the service
     */
    @Bean
    PronunciationFixService pronunciationFixService(
            PronunciationFixRepo fixes, TransactionTemplate transactions, Clock clock) {
        return new PronunciationFixService(fixes, transactions, clock);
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
     * Saving, changing and withdrawing pack entries.
     *
     * @param entries the entry repository
     * @param transactions transactions over the pool
     * @param clock the wall clock
     * @return the service
     */
    @Bean
    PackEntryService packEntryService(PackEntryRepo entries, TransactionTemplate transactions, Clock clock) {
        return new PackEntryService(entries, transactions, clock);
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
     * @param transactions transactions over the pool
     * @param clock the wall clock
     * @param baseUrl the address of the site, which starts every link
     * @return the service
     */
    @Bean
    InviteService inviteService(
            InviteRepo invites,
            PackEntryRepo entries,
            TransactionTemplate transactions,
            Clock clock,
            @Value("${werger.site.base-url}") String baseUrl) {
        return new InviteService(invites, entries, transactions, clock, baseUrl);
    }

    /**
     * The connection to the {@code dengjen-tts-grpc} server, which listens on loopback only, so it runs beside Werger.
     * Nothing connects until the first call.
     *
     * @param target the server's {@code host:port}
     * @return the channel, shut down by Spring on exit
     */
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel dengjenChannel(@Value("${werger.speech.grpc-target}") String target) {
        return ManagedChannelBuilder.forTarget(target).usePlaintext().build();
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
