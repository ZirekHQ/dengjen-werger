package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Invite;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class InviteServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
    private static final User SPEAKER = user(Role.CONTRIBUTOR);
    private static final User OTHER = user(Role.CONTRIBUTOR);
    private static final User THIRD = user(Role.CONTRIBUTOR);
    private static final User MAINTAINER = user(Role.MAINTAINER);
    private static final String BASE = "https://werger.example.org";

    /** In memory; the SQL and the race are proven against Postgres in the integration tests. */
    private static final class StubInvites extends InviteRepo {
        final Map<String, Invite> rows = new LinkedHashMap<>();
        final Set<UUID> inactive = new LinkedHashSet<>();

        StubInvites() {
            super(new JdbcTemplate());
        }

        @Override
        public boolean languageExists(String code) {
            return code.equals("kmr") || code.equals("ckb");
        }

        @Override
        public void lockSpeaker(String language, UUID user) {
            // These tests run on one thread, so nothing competes for the lock.
        }

        @Override
        public int openLinks(String language, UUID inviter, Instant now) {
            return (int) rows.values().stream()
                    .filter(invite -> invite.language().equals(language)
                            && invite.inviter().equals(inviter)
                            && invite.acceptedBy().isEmpty()
                            && now.isBefore(invite.expiresAt()))
                    .count();
        }

        @Override
        public void create(String token, String language, UUID inviter, Instant expiresAt) {
            rows.put(token, new Invite(language, inviter, expiresAt, Optional.empty()));
        }

        @Override
        public boolean lockActiveAccount(UUID user) {
            return !inactive.contains(user);
        }

        @Override
        public Optional<Invite> lock(String token) {
            return Optional.ofNullable(rows.get(token)).filter(invite -> !inactive.contains(invite.inviter()));
        }

        @Override
        public void markAccepted(String token, UUID user) {
            rows.computeIfPresent(
                    token, (_, old) -> new Invite(old.language(), old.inviter(), old.expiresAt(), Optional.of(user)));
        }
    }

    private static final class StubSpeakers extends PackEntryRepo {
        final Set<UUID> speakers = new LinkedHashSet<>();

        StubSpeakers() {
            super(new JdbcTemplate());
        }

        @Override
        public boolean isSpeaker(String language, UUID user) {
            return speakers.contains(user);
        }

        @Override
        public boolean addSpeaker(String language, UUID user) {
            return speakers.add(user);
        }
    }

    private final StubInvites invites = new StubInvites();
    private final StubSpeakers speakers = new StubSpeakers();
    private final InviteService service = service(NOW, BASE);

    private static User user(Role role) {
        return new User(
                UUID.randomUUID(),
                "unused",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private InviteService service(Instant now, String baseUrl) {
        return new InviteService(
                invites, speakers, NoTransactions.accounts(), Clock.fixed(now, ZoneOffset.UTC), baseUrl);
    }

    @BeforeEach
    void speaks() {
        speakers.speakers.add(SPEAKER.id());
    }

    private static URI link(Result<InviteError, URI> result) {
        return result.fold(error -> URI.create(error.toString()), made -> made);
    }

    private String invited() {
        return link(service.invite(SPEAKER, "kmr")).getQuery().substring("invite=".length());
    }

    @Test
    void the_link_carries_a_random_256_bit_token_below_the_base_url() {
        String first = invited();
        String second = invited();

        assertThat(first).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(second);
        assertThat(Base64.getUrlDecoder().decode(first)).hasSize(32);
        assertThat(link(service.invite(SPEAKER, "kmr")).toString()).startsWith(BASE + "/?invite=");
    }

    @Test
    void a_slash_at_the_end_of_the_base_url_changes_nothing() {
        for (String base :
                List.of("https://example.org/werger", "https://example.org/werger/", "https://example.org/werger//")) {
            assertThat(link(service(NOW, base).invite(SPEAKER, "kmr")).toString())
                    .startsWith("https://example.org/werger/?invite=");
        }
    }

    @Test
    void a_base_url_that_is_not_an_absolute_http_url_is_refused() {
        for (String bad : List.of(
                "",
                " ",
                "werger.example.org",
                "/werger",
                "ftp://example.org",
                "https:///x",
                "https:x",
                "https://example.org/?a=b",
                "https://example.org/#top",
                "https://exa mple.org")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> service(NOW, bad))
                    .withMessageContaining("werger.site.base-url");
        }
    }

    @Test
    void a_base_url_with_user_info_is_refused_without_repeating_it() {
        for (String bad : List.of("https://user:secret@example.org", "https://secret@example.org")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> service(NOW, bad))
                    .withMessageContaining("werger.site.base-url")
                    .withMessageNotContaining("secret");
        }
    }

    @Test
    void a_link_is_valid_for_14_days() {
        String token = invited();

        assertThat(invites.rows.get(token).expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(14)));
    }

    @Test
    void only_a_speaker_invites() {
        for (User stranger : List.of(OTHER, MAINTAINER)) {
            assertThat(service.invite(stranger, "kmr")).isEqualTo(Result.err(new InviteError.NotSpeaker()));
        }
        assertThat(invites.rows).isEmpty();
    }

    @Test
    void nobody_invites_to_an_unknown_language() {
        assertThat(service.invite(SPEAKER, "zzz")).isEqualTo(Result.err(new InviteError.NoSuchLanguage()));
    }

    private List<String> fiveOpenLinks() {
        return Stream.generate(this::invited).limit(5).toList();
    }

    private void expectNoMoreLinks(User speaker) {
        assertThat(service.invite(speaker, "kmr")).isEqualTo(Result.err(new InviteError.TooManyLinks()));
    }

    @Test
    void a_speaker_holds_at_most_five_open_links() {
        fiveOpenLinks();

        expectNoMoreLinks(SPEAKER);
        assertThat(invites.rows).hasSize(5);
    }

    @Test
    void a_maintainer_has_the_same_limit() {
        speakers.speakers.add(MAINTAINER.id());
        for (int i = 0; i < 5; i++) {
            assertThat(service.invite(MAINTAINER, "kmr")).isInstanceOf(Result.Ok.class);
        }

        expectNoMoreLinks(MAINTAINER);
    }

    @Test
    void a_used_link_frees_its_place() {
        service.accept(OTHER, fiveOpenLinks().getFirst());

        assertThat(service.invite(SPEAKER, "kmr")).isInstanceOf(Result.Ok.class);
        expectNoMoreLinks(SPEAKER);
    }

    @Test
    void an_expired_link_frees_its_place() {
        fiveOpenLinks();

        assertThat(service(NOW.plus(Duration.ofDays(14)), BASE).invite(SPEAKER, "kmr"))
                .isInstanceOf(Result.Ok.class);
    }

    @Test
    void the_limit_counts_one_speaker_and_one_language() {
        fiveOpenLinks();
        speakers.speakers.add(OTHER.id());

        assertThat(service.invite(OTHER, "kmr")).isInstanceOf(Result.Ok.class);
        assertThat(service.invite(SPEAKER, "ckb")).isInstanceOf(Result.Ok.class);
    }

    @Test
    void accept_makes_the_user_a_speaker() {
        String token = invited();

        assertThat(service.accept(OTHER, token)).isEqualTo(Result.ok("kmr"));

        assertThat(speakers.speakers).contains(OTHER.id());
    }

    @Test
    void token_is_single_use() {
        String token = invited();
        service.accept(OTHER, token);

        assertThat(service.accept(THIRD, token)).isEqualTo(Result.err(new InviteError.Used()));
        assertThat(speakers.speakers).doesNotContain(THIRD.id());
    }

    @Test
    void a_speaker_gets_the_language_even_from_a_used_link() {
        String token = invited();
        service.accept(OTHER, token);

        assertThat(service.accept(OTHER, token)).isEqualTo(Result.ok("kmr"));

        speakers.speakers.add(THIRD.id());
        assertThat(service.accept(THIRD, token)).isEqualTo(Result.ok("kmr"));
    }

    @Test
    void a_speaker_still_hears_that_a_link_is_unknown_or_expired() {
        String unused = invited();
        String used = invited();
        service.accept(OTHER, used);
        InviteService later = service(NOW.plus(Duration.ofDays(15)), BASE);

        assertThat(service.accept(OTHER, "nothing")).isEqualTo(Result.err(new InviteError.Unknown()));
        assertThat(later.accept(OTHER, unused)).isEqualTo(Result.err(new InviteError.Expired()));
        assertThat(later.accept(OTHER, used)).isEqualTo(Result.err(new InviteError.Used()));
    }

    @Test
    void an_unknown_token_is_refused() {
        assertThat(service.accept(OTHER, "nothing")).isEqualTo(Result.err(new InviteError.Unknown()));
        assertThat(speakers.speakers).doesNotContain(OTHER.id());
    }

    @Test
    void the_link_of_an_inactive_sender_is_unknown() {
        String token = invited();
        invites.inactive.add(SPEAKER.id());

        assertThat(service.accept(OTHER, token)).isEqualTo(Result.err(new InviteError.Unknown()));
        assertThat(speakers.speakers).doesNotContain(OTHER.id());
    }

    @Test
    void the_sender_gets_nothing_from_their_own_link_even_when_it_is_used_and_expired() {
        String token = invited();
        service.accept(OTHER, token);

        assertThat(service(NOW.plus(Duration.ofDays(15)), BASE).accept(SPEAKER, token))
                .isEqualTo(Result.err(new InviteError.OwnInvite()));
    }

    @Test
    void a_used_link_says_used_even_after_it_expired() {
        String token = invited();
        service.accept(OTHER, token);

        assertThat(service(NOW.plus(Duration.ofDays(15)), BASE).accept(THIRD, token))
                .isEqualTo(Result.err(new InviteError.Used()));
    }

    @Test
    void a_link_expires_after_14_days() {
        String token = invited();
        Instant end = NOW.plus(Duration.ofDays(14));

        assertThat(service(end, BASE).accept(OTHER, token)).isEqualTo(Result.err(new InviteError.Expired()));
        assertThat(speakers.speakers).doesNotContain(OTHER.id());
        assertThat(service(end.minusMillis(1), BASE).accept(OTHER, token)).isEqualTo(Result.ok("kmr"));
    }

    @Test
    void a_speaker_who_opens_a_link_leaves_it_for_somebody_else() {
        String token = invited();
        speakers.speakers.add(OTHER.id());

        assertThat(service.accept(OTHER, token)).isEqualTo(Result.ok("kmr"));
        assertThat(service.accept(THIRD, token)).isEqualTo(Result.ok("kmr"));
    }

    @Test
    void an_account_that_turned_inactive_does_not_become_a_speaker() {
        String token = invited();
        invites.inactive.add(OTHER.id());

        assertThat(service.accept(OTHER, token)).isEqualTo(Result.err(new InviteError.NotActive()));
        assertThat(speakers.speakers).doesNotContain(OTHER.id());
        assertThat(service.accept(THIRD, token)).isEqualTo(Result.ok("kmr"));
    }
}
