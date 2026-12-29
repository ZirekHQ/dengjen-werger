package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.Invite;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class InviteIT {
    private ItFixture db;
    private PackEntryRepo speakers;
    private InviteRepo invites;
    private InviteService service;
    private String language;
    private User sender;

    @BeforeEach
    void connect() {
        db = ItFixture.open("invite-it");
        speakers = new PackEntryRepo(db.jdbc());
        invites = new InviteRepo(db.jdbc());
        service = service(invites);
        language = db.newLanguage();
        sender = user();
        speakers.addSpeaker(language, sender.id());
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private InviteService service(InviteRepo repo) {
        return new InviteService(repo, speakers, db.transactions(), Clock.systemUTC(), "http://localhost:8080");
    }

    private User user() {
        return new User(
                db.newUser(),
                "unused",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private String invited() {
        URI link = service.invite(sender, language).fold(error -> URI.create(""), made -> made);
        return link.getQuery().substring("invite=".length());
    }

    private Optional<UUID> acceptedBy(String token) {
        return Optional.ofNullable(db.jdbc()
                .queryForObject("select accepted_by from language_invites where token = ?", UUID.class, token));
    }

    private void setStatus(User user, String status) {
        db.jdbc().update("update users set status = ?::user_status where id = ?", status, user.id());
    }

    @Test
    void accept_makes_the_user_a_speaker_and_marks_the_link() {
        User guest = user();
        String token = invited();

        assertThat(service.accept(guest, token)).isEqualTo(Result.ok(language));

        assertThat(speakers.isSpeaker(language, guest.id())).isTrue();
        assertThat(acceptedBy(token)).contains(guest.id());
        assertThat(service.accept(user(), token)).isEqualTo(Result.err(new InviteError.Used()));
    }

    @Test
    void the_stored_link_reads_back() {
        Instant expiry = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        String token = UUID.randomUUID().toString();
        invites.create(token, language, sender.id(), expiry);

        Optional<Invite> stored = invites.lock(token);
        assertThat(stored).contains(new Invite(language, sender.id(), expiry, Optional.empty()));
        assertThat(invites.lock("nothing")).isEmpty();
        assertThat(invites.languageExists(language)).isTrue();
        assertThat(invites.languageExists("x-nowhere")).isFalse();
    }

    @Test
    void an_expired_link_grants_nothing() {
        User guest = user();
        String token = invited();
        db.jdbc().update("update language_invites set expires_at = now() - interval '1 second' where token = ?", token);

        assertThat(service.accept(guest, token)).isEqualTo(Result.err(new InviteError.Expired()));

        assertThat(speakers.isSpeaker(language, guest.id())).isFalse();
        assertThat(acceptedBy(token)).isEmpty();
    }

    @Test
    void a_speaker_leaves_the_link_unused() {
        User guest = user();
        speakers.addSpeaker(language, guest.id());
        String token = invited();

        assertThat(service.accept(guest, token)).isEqualTo(Result.ok(language));

        assertThat(acceptedBy(token)).isEmpty();
    }

    @Test
    void the_link_of_a_suspended_or_deleted_sender_is_unknown() {
        String token = invited();
        User guest = user();

        setStatus(sender, "suspended");
        assertThat(service.accept(guest, token)).isEqualTo(Result.err(new InviteError.Unknown()));
        new UserRepo(db.jdbc()).purge(sender.id());
        assertThat(service.accept(guest, token)).isEqualTo(Result.err(new InviteError.Unknown()));

        assertThat(speakers.isSpeaker(language, guest.id())).isFalse();
    }

    @Test
    void a_suspended_or_deleted_account_does_not_become_a_speaker() {
        String token = invited();
        User suspended = user();
        User purged = user();
        setStatus(suspended, "suspended");
        new UserRepo(db.jdbc()).purge(purged.id());

        for (User gone : List.of(suspended, purged)) {
            assertThat(service.accept(gone, token)).isEqualTo(Result.err(new InviteError.NotActive()));
        }

        assertThat(acceptedBy(token)).isEmpty();
        assertThat(db.jdbc()
                        .queryForObject(
                                "select count(*) from language_speakers where language_code = ?",
                                Integer.class,
                                language))
                .isEqualTo(1);
    }

    @Test
    void of_two_users_accepting_one_link_at_once_exactly_one_becomes_a_speaker() {
        String token = invited();
        List<User> guests = List.of(user(), user());
        // The pause widens the gap between reading the link and marking it, which the row lock must cover.
        InviteService slow = service(new InviteRepo(db.jdbc()) {
            @Override
            public Optional<Invite> lock(String held) {
                Optional<Invite> found = super.lock(held);
                pause();
                return found;
            }
        });

        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = guests.stream()
                    .map(guest -> executor.submit(() -> {
                        start.await();
                        return slow.accept(guest, token);
                    }))
                    .toList();
            start.countDown();

            assertThat(attempts.stream().map(InviteIT::get).toList())
                    .containsExactlyInAnyOrder(Result.ok(language), Result.err(new InviteError.Used()));
        }
        assertThat(IntStream.range(0, 2)
                        .filter(i -> speakers.isSpeaker(language, guests.get(i).id())))
                .hasSize(1);
    }

    @Test
    void a_purge_during_an_accept_waits_for_it() throws Exception {
        String token = invited();
        User guest = user();
        CountDownLatch locked = new CountDownLatch(1);
        CompletableFuture<Void> mayFinish = new CompletableFuture<>();
        InviteService held = service(new InviteRepo(db.jdbc()) {
            @Override
            public Optional<Invite> lock(String wanted) {
                locked.countDown();
                mayFinish.join();
                return super.lock(wanted);
            }
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accept = executor.submit(() -> held.accept(guest, token));
            Future<Boolean> purge;
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                purge = executor.submit(() -> new UserRepo(db.jdbc()).purge(guest.id()));
                assertThat(isBlocked(purge)).isTrue();
            } finally {
                // Closing the executor waits for the accept, so it must be released even when an assertion fails.
                mayFinish.complete(null);
            }
            assertThat(get(accept)).isEqualTo(Result.ok(language));
            assertThat(get(purge)).isTrue();
        }
    }

    private static boolean isBlocked(Future<?> future) throws Exception {
        try {
            future.get(500, TimeUnit.MILLISECONDS);
            return false;
        } catch (TimeoutException e) {
            return true;
        }
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
