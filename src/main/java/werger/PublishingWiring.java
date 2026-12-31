package werger;

import com.zaxxer.hikari.HikariDataSource;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import werger.adapters.HttpTimeouts;
import werger.adapters.db.AdvisoryPackLock;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.github.GitHubAppToken;
import werger.adapters.github.GitHubClient;
import werger.adapters.github.GitHubPackTarget;
import werger.service.LandingCheck;
import werger.service.OneAtATimeLandingCheck;
import werger.service.PackPublisher;
import werger.service.PackPublishing;

/** The adapters that send a language's pack to eDeng. */
@Configuration
public class PublishingWiring {
    private static final Logger LOG = LoggerFactory.getLogger(PublishingWiring.class);

    /** The publisher of packs to eDeng; empty without the GitHub App settings. */
    record EDeng(Optional<PackPublisher> publisher) {}

    /**
     * Reaches eDeng, signed by the GitHub App. Without all of the App's settings nothing is published.
     *
     * @param entries the entry repository
     * @param handRules the rules a run lists for a maintainer
     * @param transactions transactions over the pool
     * @param pool the database pool, which gives the publish lock its connection
     * @param clock the wall clock
     * @param appId the GitHub App's id
     * @param installationId the id of its installation on the organization
     * @param privateKey its private key in PEM form
     * @return the publisher, if there is one
     */
    @Bean
    EDeng eDeng(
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
            return new EDeng(Optional.empty());
        }
        RestClient http = HttpTimeouts.apply(RestClient.builder()).build();
        GitHubAppToken token = new GitHubAppToken(http, appId, Long.parseLong(installationId), privateKey, clock);
        GitHubPackTarget target = new GitHubPackTarget(new GitHubClient(http, token, "ZirekHQ", "eDeng"), "main");
        AdvisoryPackLock lock = new AdvisoryPackLock(pool, Duration.ofSeconds(30));
        return new EDeng(Optional.of(new PackPublisher(entries, handRules, target, transactions, lock)));
    }

    /**
     * Sends a language's pack to eDeng as a pull request, in the background.
     *
     * @param eDeng the publisher, if there is one
     * @return what takes the language to publish
     */
    @Bean
    Consumer<String> packPublishing(EDeng eDeng) {
        return eDeng.publisher()
                .<Consumer<String>>map(publisher -> new PackPublishing(publisher::publish))
                .orElseGet(() -> language -> {});
    }

    /**
     * Looks in the files of eDeng that a maintainer edited, before a withdrawal. Without a publisher no file holds
     * anything.
     *
     * @param eDeng the publisher, if there is one
     * @return the check
     */
    @Bean
    werger.service.HandCheck handCheck(EDeng eDeng) {
        return eDeng.publisher()
                .<werger.service.HandCheck>map(publisher -> publisher::heldByHand)
                .orElseGet(() -> _ -> java.util.Optional.of(false));
    }

    /**
     * Records what eDeng has merged, before a withdrawal, one call at a time. Without a publisher there is nothing to
     * record.
     *
     * @param eDeng the publisher, if there is one
     * @return the check
     */
    @Bean
    LandingCheck landingCheck(EDeng eDeng) {
        return eDeng.publisher()
                .<LandingCheck>map(
                        publisher -> new OneAtATimeLandingCheck(publisher::recordLanded, Duration.ofSeconds(10)))
                .orElseGet(() -> language -> true);
    }

    /**
     * Asks on start, and every hour after, for a run of each language with entries: a shutdown drops the runs that were
     * waiting, and a merge or close on eDeng announces nothing. Without the GitHub App settings nothing runs.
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
}
