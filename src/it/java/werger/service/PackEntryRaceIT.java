package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.Credit;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class PackEntryRaceIT {
    private static final int SPEAKERS = 8;

    private ItFixture db;
    private PackEntryService service;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open("pack-entry-race-it");
        service = new PackEntryService(new PackEntryRepo(db.jdbc()), accounts(), Clock.systemUTC());
        language = db.newLanguage();
    }

    private AccountGuard accounts() {
        return new AccountGuard(new UserRepo(db.jdbc()), db.transactions());
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    private User speaker() {
        User user = new User(
                db.newUser(),
                "unused",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        service.acceptTerms(user, "my own speech", new Credit.None());
        return user;
    }

    private PackEntry spelling(String letters) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                letters,
                List.of("a"),
                "av",
                List.of("a", "v"));
    }

    private <T> List<Result<EntryError, T>> race(Function<Integer, Result<EntryError, T>> attempt) throws Exception {
        return race(SPEAKERS, attempt);
    }

    private <T> List<Result<EntryError, T>> race(int attempts, Function<Integer, Result<EntryError, T>> attempt)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result<EntryError, T>>> futures = IntStream.range(0, attempts)
                    .mapToObj(i -> executor.submit((Callable<Result<EntryError, T>>) () -> {
                        start.await();
                        return attempt.apply(i);
                    }))
                    .toList();
            start.countDown();
            return futures.stream().map(PackEntryRaceIT::get).toList();
        }
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> long winners(List<Result<EntryError, T>> results) {
        return results.stream().filter(r -> r instanceof Result.Ok<?, ?>).count();
    }

    private int speakerRows() {
        return db.jdbc()
                .queryForObject(
                        "select count(*) from language_speakers where language_code = ?", Integer.class, language);
    }

    @Test
    void of_speakers_saving_the_same_letters_at_once_exactly_one_succeeds() throws Exception {
        List<User> users = IntStream.range(0, SPEAKERS).mapToObj(i -> speaker()).toList();
        users.forEach(user -> new PackEntryRepo(db.jdbc()).addSpeaker(language, user.id()));

        var results = race(i -> service.save(users.get(i), spelling("a")));

        assertThat(winners(results)).isEqualTo(1);
        assertThat(results)
                .filteredOn(r -> r instanceof Result.Err<?, ?>)
                .containsOnly(Result.err(new EntryError.Conflict()));
        assertThat(service.list(language)).hasSize(1);
    }

    @Test
    void of_simultaneous_first_entries_only_one_submitter_becomes_a_speaker() throws Exception {
        List<User> users = IntStream.range(0, SPEAKERS).mapToObj(i -> speaker()).toList();

        // Holds the gap between "has the language a speaker" and the insert open, which the row lock must cover.
        AtomicInteger read = new AtomicInteger();
        Set<Integer> backends = ConcurrentHashMap.newKeySet();
        var slow = new PackEntryService(
                new PackEntryRepo(db.jdbc()) {
                    @Override
                    public boolean lockLanguage(String code) {
                        backends.add(db.jdbc().queryForObject("select pg_backend_pid()", Integer.class));
                        return super.lockLanguage(code);
                    }

                    @Override
                    public boolean hasSpeaker(String code) {
                        boolean found = super.hasSpeaker(code);
                        awaitTheOthers(read, backends);
                        return found;
                    }
                },
                accounts(),
                Clock.systemUTC());

        var results = race(i -> slow.save(users.get(i), spelling("a" + i)));

        assertThat(winners(results)).isEqualTo(1);
        assertThat(results)
                .filteredOn(r -> r instanceof Result.Err<?, ?>)
                .containsOnly(Result.err(new EntryError.NotASpeaker()));
        assertThat(speakerRows()).isEqualTo(1);
    }

    private PackEntry saved(User by, String letters) {
        return service.save(by, spelling(letters)).fold(error -> null, entry -> entry);
    }

    private PackEntry replaced(User by, PackEntry old, String letters) {
        return service.replace(by, old.id(), spelling(letters)).fold(error -> null, entry -> entry);
    }

    private PackEntry landed(User by, String letters) {
        PackEntry entry = saved(by, letters);
        db.jdbc()
                .update(
                        "update pack_entries set status = 'landed', landed = true, one_speaker = true, "
                                + "overridden_by = submitter_id where id = ?",
                        entry.id());
        return entry;
    }

    private String row(PackEntry entry) {
        return db.jdbc()
                .queryForObject(
                        "select status::text || ' ' || one_speaker from pack_entries where id = ?",
                        String.class,
                        entry.id());
    }

    @Test
    void withdrawing_a_change_restores_the_landed_entry_as_it_was() {
        User submitter = speaker();
        PackEntry landed = landed(submitter, "a");
        PackEntry change = replaced(submitter, landed, "a");

        assertThat(service.withdraw(submitter, change.id())).isInstanceOf(Result.Ok.class);

        assertThat(row(landed)).isEqualTo("landed true");
        assertThat(row(change)).startsWith("superseded");
    }

    @Test
    void withdrawing_a_change_of_a_change_restores_the_landed_entry() {
        User submitter = speaker();
        PackEntry landed = landed(submitter, "a");
        PackEntry second = replaced(submitter, replaced(submitter, landed, "b"), "c");

        assertThat(service.withdraw(submitter, second.id())).isInstanceOf(Result.Ok.class);

        assertThat(row(landed)).isEqualTo("landed true");
        assertThat(service.list(language)).extracting(view -> view.entry().id()).containsExactly(landed.id());
    }

    @Test
    void a_change_stays_while_another_entry_holds_the_landed_letters() {
        User submitter = speaker();
        PackEntry landed = landed(submitter, "a");
        PackEntry change = replaced(submitter, landed, "b");
        PackEntry holder = saved(submitter, "a");

        assertThat(service.withdraw(submitter, change.id()))
                .isEqualTo(Result.err(new EntryError.KeyTaken(holder.id())));

        assertThat(row(change)).startsWith("pending_review");
        assertThat(row(landed)).startsWith("superseded");
    }

    @Test
    void of_simultaneous_withdrawals_of_one_change_exactly_one_succeeds() throws Exception {
        User submitter = speaker();
        PackEntry landed = landed(submitter, "a");
        PackEntry change = replaced(submitter, landed, "b");

        var results = race(i -> service.withdraw(submitter, change.id()));

        assertThat(winners(results)).isEqualTo(1);
        assertThat(results)
                .filteredOn(r -> r instanceof Result.Err<?, ?>)
                .containsOnly(Result.err(new EntryError.Conflict()));
        assertThat(row(landed)).isEqualTo("landed true");
    }

    @Test
    void two_changes_that_exchange_letters_are_conflicts_not_failures() throws Exception {
        User submitter = speaker();
        List<PackEntry> old = List.of(saved(submitter, "x"), saved(submitter, "y"));
        // Both hold their old entry before either inserts, so Postgres must break a deadlock.
        CyclicBarrier superseded = new CyclicBarrier(2);
        var crossing = new PackEntryService(
                new PackEntryRepo(db.jdbc()) {
                    @Override
                    public boolean supersede(UUID id) {
                        boolean done = super.supersede(id);
                        await(superseded);
                        return done;
                    }
                },
                accounts(),
                Clock.systemUTC());

        var results = race(2, i -> crossing.replace(submitter, old.get(i).id(), spelling(i == 0 ? "y" : "x")));

        assertThat(results).containsOnly(Result.err(new EntryError.Conflict()));
        assertThat(old).allSatisfy(entry -> assertThat(row(entry)).startsWith("pending_review"));
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Returns once every speaker has either made the same read or waits for a lock, so none can read any later. */
    private void awaitTheOthers(AtomicInteger read, Set<Integer> backends) {
        read.incrementAndGet();
        Instant deadline = Instant.now().plusSeconds(10);
        while (read.get() + waiting(backends) < SPEAKERS) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("some speaker neither read nor waited for a lock");
            }
            Thread.onSpinWait();
        }
    }

    /** How many of {@code backends} wait for a lock now; other sessions of the database server do not count. */
    private long waiting(Set<Integer> backends) {
        // pg_locks is read live; pg_stat_activity would repeat its first answer for the rest of this transaction.
        return db.jdbc().queryForList("select distinct pid from pg_locks where not granted", Integer.class).stream()
                .filter(backends::contains)
                .count();
    }

    @Test
    void a_change_onto_taken_letters_keeps_the_old_entry() {
        User submitter = speaker();
        UUID old = service.save(submitter, spelling("a")).fold(error -> null, PackEntry::id);
        service.save(submitter, spelling("b"));

        var result = service.replace(submitter, old, spelling("b"));

        assertThat(result).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(service.list(language))
                .filteredOn(view -> view.entry().id().equals(old))
                .extracting(EntryView::status)
                .containsExactly(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void of_simultaneous_changes_to_one_entry_exactly_one_succeeds() throws Exception {
        User submitter = speaker();
        var saved = service.save(submitter, spelling("a"));
        UUID old = saved.fold(error -> null, PackEntry::id);

        var results = race(i -> service.replace(submitter, old, spelling("a" + i)));

        assertThat(winners(results)).isEqualTo(1);
        assertThat(service.list(language))
                .extracting(EntryView::status)
                .containsExactly(PackEntryStatus.PENDING_REVIEW);
    }
}
