package werger.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Invite;
import werger.domain.User;
import werger.ports.Result;

/**
 * Lets a speaker of a language bring in another one by link. Callers must already have refused suspended and deleted
 * users.
 */
public class InviteService {
    private static final Duration VALIDITY = Duration.ofDays(14);
    private static final int TOKEN_BYTES = 32;
    private static final String BAD_BASE_URL = "werger.site.base-url must be an http or https URL, got: ";

    private final InviteRepo invites;
    private final PackEntryRepo speakers;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final String siteRoot;
    private final SecureRandom random = new SecureRandom();

    /**
     * Makes links below {@code baseUrl}.
     *
     * @throws IllegalArgumentException if {@code baseUrl} is not an absolute http or https URL without a query or
     *     fragment
     */
    public InviteService(
            InviteRepo invites, PackEntryRepo speakers, TransactionTemplate transactions, Clock clock, String baseUrl) {
        this.invites = invites;
        this.speakers = speakers;
        this.transactions = transactions;
        this.clock = clock;
        this.siteRoot = siteRoot(baseUrl);
    }

    /** A new link that works once, for 14 days. Only a speaker of the language gets one. */
    public Result<InviteError, URI> invite(User inviter, String language) {
        if (!invites.languageExists(language)) {
            return Result.err(new InviteError.NoSuchLanguage());
        }
        if (!speakers.isSpeaker(language, inviter.id())) {
            return Result.err(new InviteError.NotSpeaker());
        }
        String token = newToken();
        invites.create(token, language, inviter.id(), clock.instant().plus(VALIDITY));
        return Result.ok(URI.create(siteRoot + "/?invite=" + token));
    }

    /**
     * Makes {@code user} a speaker and answers the language. A user who already speaks it gets the same answer, and the
     * link stays unused.
     */
    public Result<InviteError, String> accept(User user, String token) {
        return Objects.requireNonNull(transactions.execute(status -> redeem(user.id(), token)));
    }

    // Every accept locks the account first, then the link, so two accepts cannot deadlock.
    private Result<InviteError, String> redeem(UUID user, String token) {
        if (!invites.lockActiveAccount(user)) {
            return Result.err(new InviteError.NotActive());
        }
        Optional<Invite> found = invites.lock(token);
        if (found.isEmpty()) {
            return Result.err(new InviteError.Unknown());
        }
        Invite invite = found.get();
        return refusal(user, invite)
                .map(Result::<InviteError, String>err)
                .orElseGet(() -> join(user, token, invite.language()));
    }

    private Optional<InviteError> refusal(UUID user, Invite invite) {
        if (invite.inviter().equals(user)) {
            return Optional.of(new InviteError.OwnInvite());
        }
        if (invite.acceptedBy().isPresent()) {
            return Optional.of(new InviteError.Used());
        }
        return clock.instant().isBefore(invite.expiresAt()) ? Optional.empty() : Optional.of(new InviteError.Expired());
    }

    private Result<InviteError, String> join(UUID user, String token, String language) {
        if (speakers.addSpeaker(language, user)) {
            invites.markAccepted(token, user);
        }
        return Result.ok(language);
    }

    private String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String siteRoot(String baseUrl) {
        String trimmed = baseUrl.strip();
        try {
            URI uri = new URI(trimmed);
            boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (web && uri.getHost() != null && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return trimmed.replaceFirst("/+$", "");
            }
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(BAD_BASE_URL + baseUrl, e);
        }
        throw new IllegalArgumentException(BAD_BASE_URL + baseUrl);
    }
}
