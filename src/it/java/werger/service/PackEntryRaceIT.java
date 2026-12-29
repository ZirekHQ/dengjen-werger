package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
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
        service = new PackEntryService(new PackEntryRepo(db.jdbc()), db.transactions(), Clock.systemUTC());
        language = db.newLanguage();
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

    private List<Result<EntryError, PackEntry>> race(Function<Integer, Result<EntryError, PackEntry>> attempt)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result<EntryError, PackEntry>>> futures = IntStream.range(0, SPEAKERS)
                    .mapToObj(i -> executor.submit((Callable<Result<EntryError, PackEntry>>) () -> {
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

    private static long winners(List<Result<EntryError, PackEntry>> results) {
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

        var results = race(i -> service.save(users.get(i), spelling("a")));

        assertThat(winners(results)).isEqualTo(1);
        assertThat(results)
                .filteredOn(r -> r instanceof Result.Err<?, ?>)
                .containsOnly(Result.err(new EntryError.Conflict()));
        assertThat(service.list(language)).hasSize(1);
        assertThat(speakerRows()).isEqualTo(1);
    }

    @Test
    void of_simultaneous_first_entries_only_one_submitter_becomes_a_speaker() throws Exception {
        List<User> users = IntStream.range(0, SPEAKERS).mapToObj(i -> speaker()).toList();

        // The pause widens the gap between "is the language empty" and the insert, which the row lock must cover.
        var slow = new PackEntryService(
                new PackEntryRepo(db.jdbc()) {
                    @Override
                    public boolean hasEntries(String code) {
                        boolean found = super.hasEntries(code);
                        pause();
                        return found;
                    }
                },
                db.transactions(),
                Clock.systemUTC());

        var results = race(i -> slow.save(users.get(i), spelling("a" + i)));

        assertThat(winners(results)).isEqualTo(SPEAKERS);
        assertThat(speakerRows()).isEqualTo(1);
    }

    private static void pause() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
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
