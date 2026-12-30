package werger.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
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
    /** The most links of one speaker to one language that can be unused and unexpired at once. */
    public static final int MAX_OPEN_LINKS = 5;

    private static final Duration VALIDITY = Duration.ofDays(14);
    private static final int TOKEN_BYTES = 32;
    // The refused value is left out: it can hold a password.
    private static final String BAD_BASE_URL =
            "werger.site.base-url must be an http or https URL without user info, query or fragment";

    private final InviteRepo invites;
    private final PackEntryRepo speakers;
    private final AccountGuard accounts;
    private final Clock clock;
    private final String siteRoot;
    private final SecureRandom random = new SecureRandom();

    /**
     * Makes links below {@code baseUrl}.
     *
     * @throws IllegalArgumentException if {@code baseUrl} is not an absolute http or https URL without user info, query
     *     or fragment
     */
    public InviteService(
            InviteRepo invites, PackEntryRepo speakers, AccountGuard accounts, Clock clock, String baseUrl) {
        this.invites = invites;
        this.speakers = speakers;
        this.accounts = accounts;
        this.clock = clock;
        this.siteRoot = siteRoot(baseUrl);
    }

    /** A new link that works once, for 14 days. Only a speaker with a place free for another open link gets one. */
    public Result<InviteError, URI> invite(User inviter, String language) {
        if (!invites.languageExists(language)) {
            return Result.err(new InviteError.NoSuchLanguage());
        }
        if (!speakers.isSpeaker(language, inviter.id())) {
            return Result.err(new InviteError.NotSpeaker());
        }
        return accounts.save(inviter.id(), new InviteError.AccountDeleted(), () -> newLink(inviter.id(), language));
    }

    // Nothing else locks a speaker's row, so no transaction that waits here can hold what the holder waits for.
    private Result<InviteError, URI> newLink(UUID inviter, String language) {
        invites.lockSpeaker(language, inviter);
        Instant now = clock.instant();
        if (invites.openLinks(language, inviter, now) >= MAX_OPEN_LINKS) {
            return Result.err(new InviteError.TooManyLinks());
        }
        String token = newToken();
        invites.create(token, language, inviter, now.plus(VALIDITY));
        return Result.ok(URI.create(siteRoot + "/?invite=" + token));
    }

    /**
     * Makes {@code user} a speaker and answers the language. A user who already speaks it gets the same answer, even
     * when somebody has used the link, unless the link has expired; the link is not marked as used.
     */
    public Result<InviteError, String> accept(User user, String token) {
        return accounts.save(user.id(), new InviteError.AccountDeleted(), () -> redeem(user.id(), token));
    }

    // An accept shares both account locks, its own and the sender's, so two accepts never wait on each other for an
    // account. Only the link's own lock, taken after the caller's account, makes a second accept wait.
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
        boolean expired = !clock.instant().isBefore(invite.expiresAt());
        if (invite.acceptedBy().isPresent()) {
            boolean harmless = !expired && speakers.isSpeaker(invite.language(), user);
            return harmless ? Optional.empty() : Optional.of(new InviteError.Used());
        }
        return expired ? Optional.of(new InviteError.Expired()) : Optional.empty();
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
            if (isSiteAddress(uri)) {
                return withoutTrailingSlashes(trimmed);
            }
        } catch (URISyntaxException _) {
            throw new IllegalArgumentException(BAD_BASE_URL);
        }
        throw new IllegalArgumentException(BAD_BASE_URL);
    }

    private static String withoutTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private static boolean isSiteAddress(URI uri) {
        boolean web = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
        return web
                && uri.getHost() != null
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
    }
}
