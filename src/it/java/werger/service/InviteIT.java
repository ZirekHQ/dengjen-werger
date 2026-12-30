package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
        AccountGuard accounts = new AccountGuard(new UserRepo(db.jdbc()), db.transactions());
        return new InviteService(repo, speakers, accounts, Clock.systemUTC(), "http://localhost:8080");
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
        URI link = service.invite(sender, language).fold(_ -> URI.create(""), made -> made);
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
        assertThat(service.accept(guest, token)).isEqualTo(Result.ok(language));
    }

    @Test
    void an_accept_waits_for_a_suspension_of_the_sender_and_then_finds_no_link() {
        String token = invited();
        User guest = user();
        Set<Integer> backends = ConcurrentHashMap.newKeySet();
        InviteService watched = service(new InviteRepo(db.jdbc()) {
            @Override
            public Optional<Invite> lock(String wanted) {
                backends.add(backend());
                return super.lock(wanted);
            }
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accept = db.transactions().execute(_ -> {
                setStatus(sender, "suspended");
                var pending = executor.submit(() -> watched.accept(guest, token));
                awaitBlocked(pending, backends);
                return pending;
            });
            assertThat(get(accept)).isEqualTo(Result.err(new InviteError.Unknown()));
        }
        assertThat(speakers.isSpeaker(language, guest.id())).isFalse();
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

        assertThat(service.accept(suspended, token)).isEqualTo(Result.err(new InviteError.NotActive()));
        assertThat(service.accept(purged, token)).isEqualTo(Result.err(new InviteError.AccountDeleted()));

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
        Set<Integer> backends = ConcurrentHashMap.newKeySet();
        AtomicInteger read = new AtomicInteger();
        // Neither marks the link until the other has read it too or waits for it, which the row lock must force.
        InviteService slow = service(new InviteRepo(db.jdbc()) {
            @Override
            public Optional<Invite> lock(String held) {
                backends.add(backend());
                Optional<Invite> found = super.lock(held);
                read.incrementAndGet();
                await(() -> read.get() + waiting(backends) >= 2);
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

        Set<Integer> backends = ConcurrentHashMap.newKeySet();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accept = executor.submit(() -> held.accept(guest, token));
            Future<Boolean> purge;
            try {
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                purge = executor.submit(() -> db.transactions().execute(_ -> {
                    backends.add(backend());
                    return new UserRepo(db.jdbc()).purge(guest.id());
                }));
                awaitBlocked(purge, backends);
            } finally {
                // Closing the executor waits for the accept, so it must be released even when an assertion fails.
                mayFinish.complete(null);
            }
            assertThat(get(accept)).isEqualTo(Result.ok(language));
            assertThat(get(purge)).isTrue();
        }
    }

    @Test
    void used_expired_and_other_links_are_not_open() {
        String used = invited();
        String expired = invited();
        invited();
        service.accept(user(), used);
        db.jdbc().update("update language_invites set expires_at = now() where token = ?", expired);
        String otherLanguage = db.newLanguage();

        assertThat(invites.openLinks(language, sender.id(), Instant.now())).isEqualTo(1);
        assertThat(invites.openLinks(otherLanguage, sender.id(), Instant.now())).isZero();
        assertThat(invites.openLinks(language, user().id(), Instant.now())).isZero();
    }

    @Test
    void of_two_links_asked_for_at_once_at_four_open_exactly_one_is_made() {
        for (int i = 0; i < 4; i++) {
            invited();
        }
        Set<Integer> backends = ConcurrentHashMap.newKeySet();
        AtomicInteger counted = new AtomicInteger();
        // Neither stores its link until the other has counted too or waits for it, which the row lock must force.
        InviteService slow = service(new InviteRepo(db.jdbc()) {
            @Override
            public void lockSpeaker(String code, UUID speaker) {
                backends.add(backend());
                super.lockSpeaker(code, speaker);
            }

            @Override
            public int openLinks(String code, UUID inviter, Instant now) {
                int open = super.openLinks(code, inviter, now);
                counted.incrementAndGet();
                await(() -> counted.get() + waiting(backends) >= 2);
                return open;
            }
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = IntStream.range(0, 2)
                    .mapToObj(_ -> executor.submit(() -> slow.invite(sender, language)))
                    .toList();

            assertThat(attempts.stream().map(InviteIT::get).toList())
                    .filteredOn(result -> result instanceof Result.Ok<?, ?>)
                    .hasSize(1);
        }
        assertThat(invites.openLinks(language, sender.id(), Instant.now())).isEqualTo(5);
    }

    private int backend() {
        return db.jdbc().queryForObject("select pg_backend_pid()", Integer.class);
    }

    /** How many of {@code backends} wait for a lock now; other sessions of the database server do not count. */
    private long waiting(Set<Integer> backends) {
        return db.jdbc().queryForList("select distinct pid from pg_locks where not granted", Integer.class).stream()
                .filter(backends::contains)
                .count();
    }

    private void awaitBlocked(Future<?> blocked, Set<Integer> backends) {
        await(() -> {
            assertThat(blocked.isDone())
                    .as("finished without waiting for a lock")
                    .isFalse();
            return waiting(backends) > 0;
        });
    }

    private static void await(BooleanSupplier reached) {
        Instant deadline = Instant.now().plusSeconds(10);
        while (!reached.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("waited too long");
            }
            Thread.onSpinWait();
        }
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
