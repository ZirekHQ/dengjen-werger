package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import werger.adapters.db.AdvisoryPackLock;
import werger.adapters.db.Db;
import werger.adapters.db.DbConfig;
import werger.adapters.db.HandRuleRepo;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.UserRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.HandRule;
import werger.domain.ListedHandRule;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.PackLock;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

class PackPublisherIT {
    private static final URI PULL = URI.create("https://github.com/ZirekHQ/eDeng/pull/3");
    private static final int ROUNDS = 25;

    private static final class StubTarget implements PackTarget {
        Optional<String> content = Optional.empty();
        Optional<String> words = Optional.empty();
        Optional<String> handList = Optional.empty();
        final List<String> proposed = new CopyOnWriteArrayList<>();
        Runnable onCurrent = () -> {};
        Runnable onPropose = () -> {};
        Runnable onBeside = () -> {};
        boolean unreadable;
        final AtomicInteger withdrawals = new AtomicInteger();

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            onCurrent.run();
            if (unreadable) {
                return Result.err(new SourceError.Transient("down"));
            }
            return Result.ok(new Snapshot(content, "main-sha", "drafts/" + language + "/language.toml"));
        }

        @Override
        public Result<SourceError, Snapshot> beside(Snapshot pack, String name) {
            onBeside.run();
            Optional<String> file = name.equals(WordFile.NAME)
                    ? words
                    : Optional.of(name).filter(HandList.NAME::equals).flatMap(_ -> handList);
            return Result.ok(new Snapshot(file, pack.revision(), "drafts/beside/" + name));
        }

        @Override
        public Result<SourceError, URI> propose(
                String language, Snapshot base, String file, String description, BooleanSupplier held) {
            onPropose.run();
            if (!held.getAsBoolean()) {
                return Result.err(new SourceError.Transient("the lock is gone"));
            }
            proposed.add(file);
            return Result.ok(PULL);
        }

        @Override
        public Result<SourceError, Void> withdraw(String language, BooleanSupplier held) {
            withdrawals.incrementAndGet();
            return Result.ok(null);
        }

        /** Merges into the word file where there is one, as that is then what was proposed. */
        void merge() {
            Optional<String> merged = Optional.of(proposed.getLast());
            if (words.isPresent()) {
                words = merged;
            } else {
                content = merged;
            }
        }
    }

    private final StubTarget target = new StubTarget();
    private ItFixture fixture;
    private PackEntryRepo entries;
    private PackPublisher publisher;
    private PackEntryService service;
    private UUID submitter;
    private String language;

    @BeforeEach
    void open() {
        fixture = ItFixture.open("packpublisher");
        entries = new PackEntryRepo(fixture.jdbc());
        publisher = publisher(target, Duration.ofSeconds(10));
        service = serviceOn(entries);
        submitter = fixture.newUser();
        language = newCode();
        landedBase();
        // Without a file, a run would take the landed base for gone.
        target.content = PackFile.render(new werger.domain.Language(language, "It"), entries.list(language), List.of());
    }

    @AfterEach
    void close() {
        if (fixture != null) {
            fixture.close();
        }
    }

    private PackPublisher publisher(StubTarget to, Duration wait) {
        return new PackPublisher(
                entries,
                new HandRuleRepo(fixture.jdbc()),
                to,
                fixture.transactions(),
                new AdvisoryPackLock(fixture.pool(), wait));
    }

    private String newCode() {
        while (true) {
            String code = ThreadLocalRandom.current()
                    .ints(3, 'a', 'z' + 1)
                    .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                    .toString();
            int created = fixture.jdbc()
                    .update(
                            "insert into languages (code, name, base_voice, created_by) values (?, 'It', 'a-voice', ?)"
                                    + " on conflict (code) do nothing",
                            code,
                            submitter);
            if (created == 1) {
                return code;
            }
        }
    }

    /** A pack needs a spelling, so every test starts with one that has landed. */
    private void landedBase() {
        PackEntry sound = stored(new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                "m",
                SoundClass.CONSONANT,
                "word"));
        PackEntry spelling = stored(new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                "m",
                List.of("m"),
                "om",
                List.of("m")));
        for (PackEntry entry : List.of(sound, spelling)) {
            move(entry, PackEntryStatus.APPROVED);
            assertThat(settle(row(entry))).isTrue();
        }
    }

    private PackEntry stored(PackEntry entry) {
        assertThat(entries.insertIfFree(entry)).isTrue();
        return entry;
    }

    private PackEntry draft(String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                symbol,
                SoundClass.VOWEL,
                "word");
    }

    private PackEntry vowel(String symbol) {
        return stored(draft(symbol));
    }

    private PackEntry approvedVowel(String symbol) {
        PackEntry entry = vowel(symbol);
        move(entry, PackEntryStatus.APPROVED);
        return entry;
    }

    private void move(PackEntry entry, PackEntryStatus to) {
        ReviewState from = state(entry);
        assertThat(entries.move(entry.id(), from, from.decided(to))).isTrue();
    }

    private ReviewState state(PackEntry entry) {
        return entries.reviewState(entry.id()).orElseThrow();
    }

    private PackRow row(PackEntry entry) {
        return entries.packRows(language).stream()
                .filter(row -> row.entry().id().equals(entry.id()))
                .findFirst()
                .orElseThrow();
    }

    /**
     * Settles as a run does that read {@code read} and then finds a file naming that entry and every other landed one
     * but the entry it was saved to replace.
     */
    private boolean settle(PackRow read) {
        return Boolean.TRUE.equals(fixture.transactions().execute(status -> {
            List<PackRow> now = entries.lockRows(language);
            Set<UUID> named = now.stream()
                    .filter(row -> row.state().landed())
                    .map(row -> row.entry().id())
                    .filter(id -> !read.supersedes().equals(Optional.of(id)))
                    .collect(Collectors.toSet());
            named.add(read.entry().id());
            var holding = PackSettlement.Holding.naming(entry -> named.contains(entry.id()));
            List<PackRow> changes =
                    PackSettlement.settled(List.of(read), now, holding).changes();
            changes.forEach(entries::store);
            return !changes.isEmpty();
        }));
    }

    @Test
    void a_spelling_that_left_the_file_with_its_sound_can_be_withdrawn() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        PackEntry x = confirmed(service.save(author, spellingDraft("x", "a")).fold(error -> null, entry -> entry));
        mergePack();
        publish();
        confirmed(replaced(author, a, draft("o")));
        mergePack();
        publish();

        assertThat(state(x).landed()).isFalse();
        assertThat(state(x).status()).isEqualTo(PackEntryStatus.ONE_SPEAKER);
        assertThat(service.withdraw(author, x.id())).isInstanceOf(Result.Ok.class);
    }

    @Test
    void a_change_committed_while_a_run_waits_for_the_rows_stands_in_for_the_merged_entry() throws Exception {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Future<Result<SourceError, PackPublication>>> run = new AtomicReference<>();
            PackEntry c = fixture.transactions().execute(status -> {
                PackEntry newest = changed(author, b, "i");
                run.set(executor.submit(this::publish));
                fixture.awaitBlockedByThisTransaction(run.get());
                return newest;
            });

            assertThat(run.get().get(10, TimeUnit.SECONDS)).isInstanceOf(Result.Ok.class);
            assertThat(row(c).replaces()).contains(a.id());
            assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        }
    }

    @Test
    void a_change_committed_while_a_run_waits_for_the_rows_stands_in_for_the_merged_word() throws Exception {
        String manifest = "# by hand\n[inventory]\nvowels = [\"a\", \"e\", \"i\"]\nconsonants = [\"m\"]\n";
        target.content = Optional.of(manifest);
        target.words = Optional.of(WordFile.HEADER + "om\t/m/\t\n");
        User author = author();
        PackEntry a = confirmed(service.save(author, spellingDraft("x", "a")).fold(error -> null, entry -> entry));
        mergePack();
        PackEntry b = replaced(author, a, spellingDraft("x", "e"));
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Future<Result<SourceError, PackPublication>>> run = new AtomicReference<>();
            PackEntry c = fixture.transactions().execute(status -> {
                PackEntry newest = replaced(author, b, spellingDraft("x", "i"));
                run.set(executor.submit(this::publish));
                fixture.awaitBlockedByThisTransaction(run.get());
                return newest;
            });

            assertThat(run.get().get(10, TimeUnit.SECONDS)).isInstanceOf(Result.Ok.class);
            assertThat(row(c).replaces()).contains(a.id());
            assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
            assertThat(state(a).landed()).isTrue();
        }
        assertThat(target.words).contains(WordFile.HEADER + "om\t/m/\t\nox\t/a/\t\n");
        assertThat(target.content).contains(manifest);
    }

    private static final String HAND_WRITTEN =
            "# by hand\n[inventory]\nvowels = [\"a\", \"e\"]\nconsonants = [\"m\"]\n";

    private PackEntry example(String letters, String written) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                letters,
                List.of("a"),
                written,
                List.of("a"));
    }

    private PackEntry saved(User by, PackEntry draft) {
        return service.save(by, draft).fold(error -> null, entry -> entry);
    }

    /** A hand-written pack in which one entry has landed and a second, newer one gives the same row. */
    private PackEntry landedWordSharingItsRow(User author) {
        target.content = Optional.of(HAND_WRITTEN);
        target.words = Optional.of(WordFile.HEADER + "om\t/m/\t\n");
        PackEntry old = confirmed(saved(author, example("x", "ox")));
        mergePack();
        publish();
        assertThat(state(old).landed()).isTrue();
        confirmed(saved(author, example("y", "ox")));
        return old;
    }

    private void twoRunsMerging() {
        mergePack();
        mergePack();
    }

    private void assertLanded(PackEntry entry) {
        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(entry).landed()).isTrue();
    }

    @Test
    void a_rejected_change_gives_back_the_entry_whose_row_another_entry_shares() {
        User author = author();
        PackEntry old = landedWordSharingItsRow(author);
        PackEntry change = replaced(author, old, example("z", "oz"));
        publish();
        publish();
        assertThat(row(change).replaces()).contains(old.id());

        reject(change);

        assertLanded(old);
        twoRunsMerging();
        assertLanded(old);
    }

    @Test
    void a_withdrawn_change_gives_back_the_entry_whose_row_another_entry_shares() {
        User author = author();
        PackEntry old = landedWordSharingItsRow(author);
        PackEntry change = replaced(author, old, example("z", "oz"));
        publish();
        publish();

        assertThat(service.withdraw(author, change.id())).isInstanceOf(Result.Ok.class);

        assertLanded(old);
        twoRunsMerging();
        assertLanded(old);
    }

    @Test
    void a_confirmed_change_takes_over_from_the_entry_whose_row_another_entry_shares() {
        User author = author();
        PackEntry old = landedWordSharingItsRow(author);
        PackEntry change = replaced(author, old, example("z", "oz"));
        publish();
        confirmed(change);

        twoRunsMerging();

        assertLanded(change);
        assertThat(state(old).landed()).isFalse();
        assertThat(target.words).contains(WordFile.HEADER + "om\t/m/\t\nox\t/a/\t\noz\t/a/\t\n");
    }

    @Test
    void a_pack_made_hand_written_while_a_change_waits_gives_the_entry_back_when_it_is_rejected() {
        User author = author();
        confirmed(vowel("a"));
        PackEntry old = confirmed(saved(author, example("x", "ox")));
        mergePack();
        publish();
        assertThat(state(old).landed()).isTrue();
        PackEntry change = replaced(author, old, example("z", "oz"));
        assertThat(row(change).replaces()).contains(old.id());
        target.content = Optional.of(HAND_WRITTEN);
        target.words = Optional.of(WordFile.HEADER);
        publish();
        assertThat(state(old).landed()).isTrue();
        publish();
        assertThat(row(change).replaces()).contains(old.id());
        assertThat(target.proposed.getLast()).contains("ox\t/a/\t\n");

        reject(change);

        assertLanded(old);
        twoRunsMerging();
        assertLanded(old);
    }

    private Result<SourceError, PackPublication> publish() {
        return publisher.publish(language);
    }

    private PackEntryService checkingWith(LandingCheck landing) {
        return checkingWith(landing, _ -> java.util.Optional.of(false));
    }

    private PackEntryService checkingWith(LandingCheck landing, HandCheck hand) {
        return new PackEntryService(
                entries,
                new AccountGuard(new UserRepo(fixture.jdbc()), fixture.transactions()),
                Clock.systemUTC(),
                _ -> {},
                landing,
                hand);
    }

    @Test
    void an_entry_merged_since_the_last_run_is_recorded_as_landed_and_not_withdrawn() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        publish();
        target.merge();
        int proposals = target.proposed.size();

        assertThat(checkingWith(publisher::recordLanded).withdraw(author, a.id()))
                .isEqualTo(Result.err(new EntryError.Conflict()));

        assertLanded(a);
        assertThat(target.proposed).hasSize(proposals);
        assertThat(target.withdrawals).hasValue(0);
    }

    @Test
    void a_word_merged_since_the_last_run_is_recorded_as_landed_and_not_withdrawn() {
        target.content = Optional.of(HAND_WRITTEN);
        target.words = Optional.of(WordFile.HEADER + "om\t/m/\t\n");
        User author = author();
        PackEntry x = confirmed(saved(author, example("x", "ox")));
        publish();
        target.merge();

        assertThat(checkingWith(publisher::recordLanded).withdraw(author, x.id()))
                .isEqualTo(Result.err(new EntryError.Conflict()));

        assertLanded(x);
    }

    @Test
    void a_word_in_the_hand_written_word_list_is_not_withdrawn() {
        target.content = Optional.of(HAND_WRITTEN);
        target.words = Optional.of(WordFile.HEADER);
        target.handList = Optional.of("written\tsay\tnote\nox\t/a/\t\n");
        User author = author();
        PackEntry x = confirmed(saved(author, example("x", "ox")));

        assertThat(checkingWith(publisher::recordLanded, publisher::heldByHand).withdraw(author, x.id()))
                .isEqualTo(Result.err(new EntryError.HeldByHand()));
    }

    @Test
    void a_review_while_the_word_file_is_read_is_settled_in_the_same_check() {
        target.content = Optional.of(HAND_WRITTEN);
        target.words = Optional.of(WordFile.HEADER + "om\t/m/\t\n");
        User author = author();
        PackEntry x = confirmed(saved(author, example("x", "ox")));
        publish();
        target.merge();
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);
        target.onBeside = () -> assertThat(service.review(
                        account(reviewer, Role.CONTRIBUTOR), x.id(), ReviewVerdict.APPROVED, Optional.empty()))
                .isInstanceOf(Result.Ok.class);

        assertThat(publisher.recordLanded(language)).isTrue();

        assertThat(state(x).landed()).isTrue();
        assertThat(state(x).status()).isEqualTo(PackEntryStatus.LANDED);
    }

    @Test
    void a_withdrawal_changes_nothing_while_edeng_cannot_be_read() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        target.unreadable = true;

        assertThat(checkingWith(publisher::recordLanded).withdraw(author, a.id()))
                .isEqualTo(Result.err(new EntryError.PackUnchecked()));

        assertThat(state(a).status()).isEqualTo(PackEntryStatus.ONE_SPEAKER);
    }

    @Test
    void a_withdrawal_changes_nothing_while_another_server_holds_the_publish_lock() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        PackEntryService checking = checkingWith(publisher(target, Duration.ofMillis(200))::recordLanded);

        var result = new AdvisoryPackLock(fixture.pool(), Duration.ofSeconds(1))
                .holding(language, _ -> checking.withdraw(author, a.id()));

        assertThat(result).contains(Result.err(new EntryError.PackUnchecked()));
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.ONE_SPEAKER);
    }

    @Test
    void a_pack_werger_did_not_write_leaves_a_withdrawal_as_it_was() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        target.content = Optional.of(HAND_WRITTEN);

        assertThat(checkingWith(publisher::recordLanded).withdraw(author, a.id()))
                .isInstanceOf(Result.Ok.class);
    }

    @Test
    void a_landed_entry_that_edeng_dropped_is_refused_until_a_publishing_run() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        publish();
        Optional<String> withoutIt = target.content;
        target.merge();
        assertThat(publisher.recordLanded(language)).isTrue();
        target.content = withoutIt;
        PackEntryService checking = checkingWith(publisher::recordLanded);

        assertThat(checking.withdraw(author, a.id())).isEqualTo(Result.err(new EntryError.Conflict()));
        publish();

        assertThat(checking.withdraw(author, a.id())).isInstanceOf(Result.Ok.class);
        assertThat(entries.languagesWithEntries()).contains(language);
    }

    @Test
    void a_merge_between_the_check_and_the_withdrawal_is_taken_out_by_the_next_run() {
        User author = author();
        PackEntry a = confirmed(vowel("a"));
        publish();
        PackEntryService checking = checkingWith(code -> {
            boolean checked = publisher.recordLanded(code);
            target.merge();
            return checked;
        });

        assertThat(checking.withdraw(author, a.id())).isInstanceOf(Result.Ok.class);
        Result<SourceError, PackPublication> next = publish();

        assertThat(next).isEqualTo(Result.ok(new PackPublication.Proposed(PULL, List.of())));
        assertThat(target.proposed.getLast()).doesNotContain("\"a\"");
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(state(a).landed()).isFalse();
    }

    @Test
    void concurrent_withdrawals_leave_the_database_pool_to_other_requests() throws Exception {
        User author = author();
        List<PackEntry> waiting = IntStream.range(0, 12)
                .mapToObj(n -> confirmed(vowel(String.valueOf((char) ('n' + n)))))
                .toList();
        target.onCurrent = PackPublisherIT::answerSlowly;
        try (HikariDataSource pool = Db.lazyPooled(DbConfig.fromEnv(name -> Optional.ofNullable(System.getenv(name))));
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            PackEntryService checking = serviceOver(pool);

            var results = waiting.stream()
                    .map(entry -> executor.submit(() -> checking.withdraw(author, entry.id())))
                    .toList();
            Duration slowest = slowestProbe(new JdbcTemplate(pool), results);

            assertThat(slowest).isLessThan(Duration.ofMillis(500));
            for (Future<Result<EntryError, Void>> result : results) {
                assertThat(result.get()).matches(PackPublisherIT::withdrawnOrUnchecked);
            }
        }
    }

    /** The service with production's landing check and everything on {@code pool}; it announces no change. */
    private PackEntryService serviceOver(HikariDataSource pool) {
        var jdbc = new JdbcTemplate(pool);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(pool));
        var stored = new PackEntryRepo(jdbc);
        var onPool = new PackPublisher(
                stored,
                new HandRuleRepo(jdbc),
                target,
                transactions,
                new AdvisoryPackLock(pool, Duration.ofSeconds(30)));
        return new PackEntryService(
                stored,
                new AccountGuard(new UserRepo(jdbc), transactions),
                Clock.systemUTC(),
                _ -> {},
                new OneAtATimeLandingCheck(onPool::recordLanded, Duration.ofSeconds(10)),
                onPool::heldByHand);
    }

    private static <T> Duration slowestProbe(JdbcTemplate jdbc, List<Future<T>> running) {
        Duration slowest = Duration.ZERO;
        while (!running.stream().allMatch(Future::isDone)) {
            long start = System.nanoTime();
            jdbc.queryForObject("select 1", Integer.class);
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            slowest = took.compareTo(slowest) > 0 ? took : slowest;
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
        return slowest;
    }

    // The slow GitHub read itself, not a wait for another thread.
    private static void answerSlowly() {
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
    }

    private static boolean withdrawnOrUnchecked(Result<EntryError, Void> result) {
        return result.fold(EntryError.PackUnchecked.class::isInstance, _ -> true);
    }

    @Test
    void an_only_spelling_merged_between_the_check_and_the_withdrawal_stays_until_another_is_confirmed() {
        language = newCode();
        target.content = Optional.empty();
        User author = author();
        confirmed(vowel("a"));
        PackEntry only = confirmed(saved(author, example("x", "ox")));
        publish();
        PackEntryService checking = checkingWith(code -> {
            boolean checked = publisher.recordLanded(code);
            target.merge();
            return checked;
        });
        assertThat(checking.withdraw(author, only.id())).isInstanceOf(Result.Ok.class);
        int proposals = target.proposed.size();

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.NoSpelling()));
        assertThat(target.proposed).hasSize(proposals);
        assertThat(target.content.orElseThrow()).contains("\"x\"");

        confirmed(saved(author, example("y", "oy")));
        publish();

        assertThat(target.proposed.getLast()).contains("\"y\"").doesNotContain("\"x\"");
    }

    private User account(UUID id, Role role) {
        return new User(
                id, "unused", role, UserStatus.ACTIVE, ZoneId.of("UTC"), Optional.empty(), Optional.empty(), false);
    }

    @Test
    void the_pack_names_the_volunteer_whose_entry_a_maintainer_edited() {
        User volunteer = account(fixture.newUser(), Role.CONTRIBUTOR);
        service.acceptTerms(volunteer, "a village elder", new Credit.None());
        entries.addSpeaker(language, volunteer.id());
        User maintainer = account(fixture.newUser(), Role.MAINTAINER);
        service.acceptTerms(maintainer, "the maintainer's ear", new Credit.None());
        PackEntry edited = changed(maintainer, saved(volunteer, draft("a")), "e");
        assertThat(service.override(maintainer, edited.id())).isInstanceOf(Result.Ok.class);

        publish();

        assertThat(target.proposed.getLast()).contains("a village elder", "the maintainer's ear");
    }

    private User author() {
        User user = account(submitter, Role.CONTRIBUTOR);
        service.acceptTerms(user, "my own speech", new Credit.None());
        entries.addSpeaker(language, submitter);
        return user;
    }

    private PackEntry changed(User by, PackEntry old, String symbol) {
        return service.replace(by, old.id(), draft(symbol)).fold(error -> null, entry -> entry);
    }

    /** A confirmed entry whose pull request has merged before any run has seen it. */
    private PackEntry merged(String symbol) {
        PackEntry entry = vowel(symbol);
        User maintainer = account(fixture.newUser(), Role.MAINTAINER);
        assertThat(service.override(maintainer, entry.id())).isInstanceOf(Result.Ok.class);
        publish();
        target.merge();
        return entry;
    }

    private void assertLandedAgain(PackEntry entry) {
        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(entry).landed()).isTrue();
        assertThat(state(entry).oneSpeaker()).isTrue();
    }

    @Test
    void an_entry_lands_once_the_file_holds_it() {
        PackEntry a = approvedVowel("a");

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.Proposed(PULL, List.of(a.id()))));
        assertThat(state(a).landed()).isFalse();

        target.merge();

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(a).landed()).isTrue();
    }

    @Test
    void a_merged_entry_changed_before_a_run_stays_while_the_change_waits() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(state(a).landed()).isTrue();
        assertThat(row(b).replaces()).contains(a.id());
        assertThat(service.withdraw(author, b.id())).isInstanceOf(Result.Ok.class);
        assertLandedAgain(a);
    }

    @Test
    void a_change_withdrawn_before_any_run_gives_the_merged_entry_back() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry c = changed(author, changed(author, a, "e"), "i");
        assertThat(service.withdraw(author, c.id())).isInstanceOf(Result.Ok.class);

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertLandedAgain(a);
    }

    @Test
    void a_change_rejected_before_any_run_gives_the_merged_entry_back() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);
        assertThat(service.review(
                        account(reviewer, Role.CONTRIBUTOR), b.id(), ReviewVerdict.REJECTED, Optional.empty()))
                .isInstanceOf(Result.Ok.class);

        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));

        assertLandedAgain(a);
    }

    @Test
    void a_merged_entry_that_another_holds_the_key_of_leaves_the_change_waiting() {
        User author = author();
        PackEntry a = merged("a");
        PackEntry b = changed(author, a, "e");
        PackEntry other = vowel("a");
        assertThat(service.withdraw(author, b.id())).isInstanceOf(Result.Ok.class);

        publish();

        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
        assertThat(state(a).landed()).isTrue();
        assertThat(state(other).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void every_language_with_an_entry_is_listed_for_the_start() {
        String empty = newCode();

        assertThat(entries.languagesWithEntries()).contains(language).doesNotContain(empty);
    }

    /** Runs {@code work} while another run of this language holds its lock inside the target. */
    private void whileARunHoldsTheLock(Runnable work) throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubTarget held = new StubTarget();
        held.onCurrent = () -> {
            inside.countDown();
            await(release);
        };
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = executor.submit(
                    () -> publisher(held, Duration.ofSeconds(10)).publish(language));
            try {
                await(inside);
                work.run();
            } finally {
                release.countDown();
            }
            assertThat(run.get(10, TimeUnit.SECONDS)).isInstanceOf(Result.Ok.class);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private List<ListedHandRule> seedHandList() {
        HandRuleRepo rules = new HandRuleRepo(fixture.jdbc());
        rules.add(language, new HandRule.Letters("q", List.of("q")));
        return rules.stored(language);
    }

    private List<ListedHandRule> storedRules() {
        return new HandRuleRepo(fixture.jdbc()).stored(language);
    }

    @Test
    void a_run_that_does_not_stop_early_clears_the_hand_list() {
        seedHandList();

        publish();

        assertThat(storedRules()).isEmpty();
    }

    @Test
    void a_run_that_cannot_read_the_file_leaves_the_hand_list_alone() {
        List<ListedHandRule> before = seedHandList();
        target.unreadable = true;

        assertThat(publish()).isEqualTo(Result.err(new SourceError.Transient("down")));

        assertThat(storedRules()).isEqualTo(before);
    }

    @Test
    void a_run_that_fails_while_it_settles_leaves_the_hand_list_alone() {
        List<ListedHandRule> before = seedHandList();
        var broken = new PackEntryRepo(fixture.jdbc()) {
            @Override
            public List<PackRow> lockRows(String code) {
                throw new IllegalStateException("broken");
            }
        };
        var run = new PackPublisher(broken, new HandRuleRepo(fixture.jdbc()), target, fixture.transactions(), lock());

        assertThatThrownBy(() -> run.publish(language)).hasMessage("broken");

        assertThat(storedRules()).isEqualTo(before);
    }

    @Test
    void a_run_that_finds_another_at_work_leaves_the_hand_list_alone() {
        List<ListedHandRule> before = seedHandList();

        var result = lock().holding(
                        language, _ -> publisher(target, Duration.ofMillis(200)).publish(language));

        assertThat(result).contains(Result.ok(new PackPublication.Busy()));
        assertThat(storedRules()).isEqualTo(before);
    }

    @Test
    void a_second_server_does_not_touch_a_language_that_is_being_published() throws Exception {
        approvedVowel("a");

        whileARunHoldsTheLock(() -> {
            assertThat(publisher(target, Duration.ofMillis(200)).publish(language))
                    .isEqualTo(Result.ok(new PackPublication.Busy()));
            assertThat(target.proposed).isEmpty();
        });
    }

    @Test
    void a_second_server_waits_for_the_first_and_then_publishes() throws Exception {
        approvedVowel("a");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicReference<Future<Result<SourceError, PackPublication>>> second = new AtomicReference<>();

            whileARunHoldsTheLock(() -> {
                second.set(executor.submit(this::publish));
                Awaitility.await().atMost(Duration.ofSeconds(10)).until(this::aSessionWaitsOnAnAdvisoryLock);
                assertThat(second.get().isDone()).isFalse();
            });

            assertThat(second.get().get(10, TimeUnit.SECONDS))
                    .matches(result -> result.fold(error -> false, PackPublication.Proposed.class::isInstance));
        }
    }

    private boolean aSessionWaitsOnAnAdvisoryLock() {
        Integer waiting = fixture.jdbc().queryForObject("""
                        select count(*) from pg_locks
                        where locktype = 'advisory' and not granted
                          and database = (select oid from pg_database where datname = current_database())
                          and classid = hashtext(?)::oid and objid = hashtext(?)::oid and objsubid = 2
                        """, Integer.class, ItFixture.packLockNamespace(), language);
        return waiting != null && waiting > 0;
    }

    @Test
    void another_language_is_published_while_one_is_held() throws Exception {
        String other = newCode();

        whileARunHoldsTheLock(() -> assertThat(
                        publisher(new StubTarget(), Duration.ofMillis(200)).publish(other))
                .isEqualTo(Result.ok(new PackPublication.NoSpelling())));
    }

    @Test
    void a_run_that_fails_releases_the_lock() {
        approvedVowel("a");
        target.onCurrent = () -> {
            throw new IllegalStateException("broken");
        };
        assertThatThrownBy(this::publish).isInstanceOf(IllegalStateException.class);

        assertThat(publisher(new StubTarget(), Duration.ofMillis(200)).publish(language))
                .isNotEqualTo(Result.ok(new PackPublication.Busy()));
    }

    @Test
    void what_a_run_settles_is_committed_while_it_still_holds_the_lock() {
        PackEntry a = approvedVowel("a");
        publish();
        target.merge();
        approvedVowel("e");
        List<Boolean> seen = new ArrayList<>();
        target.onPropose = () -> {
            seen.add(onAnotherThread(() -> state(a).landed()));
            throw new IllegalStateException("broken");
        };

        assertThatThrownBy(this::publish).isInstanceOf(IllegalStateException.class);

        assertThat(seen).containsExactly(true);
        assertThat(state(a).landed()).isTrue();
    }

    private static <T> T onAnotherThread(Supplier<T> work) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            return executor.submit(work::get).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void a_run_needs_no_more_than_two_connections() {
        approvedVowel("a");
        try (HikariDataSource small =
                Db.lazyPooled(DbConfig.fromEnv(name -> Optional.ofNullable(System.getenv(name))))) {
            small.setMaximumPoolSize(2);
            small.setConnectionTimeout(5000);
            var onSmall = new PackPublisher(
                    new PackEntryRepo(new JdbcTemplate(small)),
                    new HandRuleRepo(new JdbcTemplate(small)),
                    target,
                    new TransactionTemplate(new DataSourceTransactionManager(small)),
                    new AdvisoryPackLock(small, Duration.ofSeconds(1)));

            assertThat(onSmall.publish(language)).isInstanceOf(Result.Ok.class);
            target.merge();
            assertThat(onSmall.publish(language)).isEqualTo(Result.ok(new PackPublication.UpToDate()));
        }
    }

    private void terminateTheLockHolder() {
        // pg_locks shows the two keys of AdvisoryPackLock as classid and objid, with objsubid 2.
        List<Boolean> ended = fixture.jdbc().queryForList("""
                        select pg_terminate_backend(pid, 5000) from pg_locks
                        where locktype = 'advisory' and granted
                          and database = (select oid from pg_database where datname = current_database())
                          and classid = hashtext(?)::oid and objid = hashtext(?)::oid and objsubid = 2
                        """, Boolean.class, ItFixture.packLockNamespace(), language);
        assertThat(ended)
                .as("sessions ended that held the lock of %s", language)
                .containsExactly(true);
    }

    private PackLock lock() {
        return new AdvisoryPackLock(fixture.pool(), Duration.ofSeconds(10));
    }

    @Test
    void a_run_that_lost_its_lock_to_another_writes_nothing_more() {
        approvedVowel("a");
        StubTarget other = new StubTarget();
        AtomicReference<Object> second = new AtomicReference<>();
        target.onCurrent = () -> {
            terminateTheLockHolder();
            second.set(publisher(other, Duration.ofSeconds(10)).publish(language));
        };

        Result<SourceError, PackPublication> first = publisher.publish(language);

        assertThat(first).isInstanceOf(Result.Err.class);
        assertThat(target.proposed).isEmpty();
        assertThat(other.proposed).hasSize(1);
        assertThat(second.get()).isInstanceOf(Result.Ok.class);
    }

    @Test
    void a_lost_lock_does_not_hide_what_the_work_answered() {
        assertThat(lock().holding(language, held -> {
                    terminateTheLockHolder();
                    return held.getAsBoolean();
                }))
                .contains(false);
    }

    @Test
    void a_lost_lock_does_not_hide_why_the_work_failed() {
        assertThatThrownBy(() -> lock().holding(language, held -> {
                    terminateTheLockHolder();
                    throw new IllegalStateException("the work failed");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("the work failed");
    }

    @Test
    void the_lock_is_kept_on_a_server_that_ends_idle_transactions() {
        try (HikariDataSource strict =
                Db.lazyPooled(DbConfig.fromEnv(name -> Optional.ofNullable(System.getenv(name))))) {
            strict.setConnectionInitSql("set idle_in_transaction_session_timeout = '200ms'");

            assertThat(new AdvisoryPackLock(strict, Duration.ofSeconds(1)).holding(language, held -> {
                        fixture.jdbc().execute("select pg_sleep(0.6)");
                        return held.getAsBoolean();
                    }))
                    .contains(true);
        }
    }

    @Test
    void a_row_that_changed_since_it_was_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        PackRow read = row(a);
        ReviewState from = state(a);
        assertThat(entries.move(a.id(), from, from.reopened())).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a)).isEqualTo(from.reopened());
    }

    @Test
    void a_row_marked_since_it_was_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        PackRow read = row(a);
        ReviewState from = state(a);
        var marked = new ReviewState(from.status(), Optional.of(submitter), from.round(), from.landed());
        assertThat(entries.move(a.id(), from, marked)).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a).landed()).isFalse();
    }

    @Test
    void a_row_in_a_later_round_than_read_is_not_settled() {
        PackEntry a = approvedVowel("a");
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();
        PackRow read = row(a);
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();

        assertThat(settle(read)).isFalse();
        assertThat(state(a).landed()).isFalse();
    }

    @Test
    void a_reopened_row_lands_once_and_keeps_waiting() {
        PackEntry a = approvedVowel("a");
        assertThat(entries.move(a.id(), state(a), state(a).reopened())).isTrue();
        PackRow read = row(a);

        assertThat(settle(read)).isTrue();
        assertThat(settle(read)).isFalse();
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(a).landed()).isTrue();
    }

    @Test
    void settling_takes_no_entry_out_of_the_pack_that_is_still_live() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.standFor(standIn.id(), old.id());

        assertThat(settle(row(standIn))).isTrue();

        assertThat(state(old).landed()).isTrue();
    }

    @Test
    void settling_a_stand_in_takes_the_old_entry_out_of_the_pack() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        assertThat(entries.supersede(old.id())).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.recordReplacement(standIn.id(), old.id());
        entries.standFor(standIn.id(), old.id());

        assertThat(settle(row(standIn))).isTrue();

        assertThat(row(standIn).replaces()).isEmpty();
        assertThat(state(standIn).landed()).isTrue();
        assertThat(state(old).landed()).isFalse();
    }

    @Test
    void a_rolled_back_settle_leaves_both_entries_as_they_were() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        assertThat(entries.supersede(old.id())).isTrue();
        PackEntry standIn = approvedVowel("e");
        entries.recordReplacement(standIn.id(), old.id());
        entries.standFor(standIn.id(), old.id());

        fixture.transactions().executeWithoutResult(status -> {
            settle(row(standIn));
            status.setRollbackOnly();
        });

        assertThat(state(standIn).landed()).isFalse();
        assertThat(state(old).landed()).isTrue();
    }

    @Test
    void settle_against_a_reopening_lets_exactly_one_through() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry entry = approvedVowel("a" + round);
            PackRow read = row(entry);
            ReviewState from = read.state();

            var won = race(() -> settle(read), () -> entries.move(entry.id(), from, from.reopened()));

            assertThat(won.first()).isNotEqualTo(won.second());
            assertThat(state(entry).landed()).isEqualTo(won.first());
        }
    }

    @Test
    void settle_against_an_approval_or_an_override_lets_exactly_one_through() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry entry = reopenedVowel("a" + round);
            PackRow read = row(entry);
            ReviewState from = read.state();
            ReviewState to = round % 2 == 0
                    ? from.decided(PackEntryStatus.APPROVED)
                    : new ReviewState(PackEntryStatus.ONE_SPEAKER, Optional.of(submitter), from.round(), false);

            var won = race(() -> settle(read), () -> entries.move(entry.id(), from, to));

            assertThat(won.first()).isNotEqualTo(won.second());
            assertThat(state(entry).landed()).isEqualTo(won.first());
        }
    }

    @Test
    void an_approval_of_an_entry_that_lands_meanwhile_is_a_conflict() {
        PackEntry entry = reopenedVowel("a");
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);

        assertThat(landingAfterRead(entry)
                        .review(
                                account(reviewer, Role.CONTRIBUTOR),
                                entry.id(),
                                ReviewVerdict.APPROVED,
                                Optional.empty()))
                .isEqualTo(Result.err(new EntryError.Conflict()));

        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(entry).landed()).isTrue();
    }

    @Test
    void an_override_of_an_entry_that_lands_meanwhile_is_a_conflict() {
        PackEntry entry = reopenedVowel("a");

        assertThat(landingAfterRead(entry).override(account(fixture.newUser(), Role.MAINTAINER), entry.id()))
                .isEqualTo(Result.err(new EntryError.Conflict()));

        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(entry).landed()).isTrue();
    }

    @Test
    void an_approval_of_an_entry_that_is_unlanded_meanwhile_is_a_conflict() {
        PackEntry entry = approvedVowel("a");
        assertThat(settle(row(entry))).isTrue();
        assertThat(entries.move(entry.id(), state(entry), state(entry).reopened()))
                .isTrue();
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);

        assertThat(changingAfterRead(() -> unland(entry))
                        .review(
                                account(reviewer, Role.CONTRIBUTOR),
                                entry.id(),
                                ReviewVerdict.APPROVED,
                                Optional.empty()))
                .isEqualTo(Result.err(new EntryError.Conflict()));

        assertThat(state(entry).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(entry).landed()).isFalse();
    }

    /** Settles as a run does that finds a file naming no entry of the language. */
    private void unland(PackEntry entry) {
        PackRow read = row(entry);
        var holding = PackSettlement.Holding.naming(named -> false);
        fixture.transactions()
                .executeWithoutResult(
                        status -> PackSettlement.settled(List.of(read), entries.lockRows(language), holding)
                                .changes()
                                .forEach(entries::store));
    }

    private PackEntry reopenedVowel(String symbol) {
        PackEntry entry = approvedVowel(symbol);
        assertThat(entries.move(entry.id(), state(entry), state(entry).reopened()))
                .isTrue();
        return entry;
    }

    /** A service that decides on a state read just before a run settles {@code entry} as landed. */
    private PackEntryService landingAfterRead(PackEntry entry) {
        return changingAfterRead(() -> assertThat(settle(row(entry))).isTrue());
    }

    private PackEntryService changingAfterRead(Runnable change) {
        PackEntryRepo repo = new PackEntryRepo(fixture.jdbc()) {
            @Override
            public Optional<ReviewState> reviewState(UUID id) {
                Optional<ReviewState> read = super.reviewState(id);
                change.run();
                return read;
            }
        };
        return serviceOn(repo);
    }

    private PackEntryService serviceOn(PackEntryRepo repo) {
        AccountGuard accounts = new AccountGuard(new UserRepo(fixture.jdbc()), fixture.transactions());
        return new PackEntryService(repo, accounts, Clock.systemUTC());
    }

    @Test
    void settle_against_a_change_of_the_stand_in_keeps_one_entry_in_the_pack() throws Exception {
        User author = author();
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry old = approvedVowel("a" + round);
            assertThat(settle(row(old))).isTrue();
            PackEntry standIn = changed(author, old, "e" + round);
            move(standIn, PackEntryStatus.APPROVED);
            PackRow read = row(standIn);
            int number = round;

            var won = race(() -> settle(read), () -> changed(author, standIn, "i" + number));

            PackEntry inPack = won.first() ? standIn : old;
            assertThat(row(won.second()).replaces()).contains(inPack.id());
            assertThat(state(inPack).landed()).isTrue();
            assertThat(state(won.first() ? old : standIn).landed()).isFalse();
        }
    }

    @Test
    void a_run_against_the_withdrawal_of_a_change_gives_the_merged_entry_back() throws Exception {
        User author = author();
        for (int round = 0; round < ROUNDS; round++) {
            PackEntry a = merged("a" + round);
            PackEntry b = changed(author, a, "e" + round);

            var won = race(this::publish, () -> service.withdraw(author, b.id()));

            assertThat(won.second()).isInstanceOf(Result.Ok.class);
            assertLandedAgain(a);
        }
    }

    private PackEntry spellingDraft(String letters, String sound) {
        return new PackEntry.Spelling(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                letters,
                List.of(sound),
                "o" + letters,
                List.of(sound));
    }

    private PackEntry replaced(User by, PackEntry old, PackEntry draft) {
        return service.replace(by, old.id(), draft).fold(error -> null, entry -> entry);
    }

    private PackEntry confirmed(PackEntry entry) {
        User maintainer = account(fixture.newUser(), Role.MAINTAINER);
        assertThat(service.override(maintainer, entry.id())).isInstanceOf(Result.Ok.class);
        return entry;
    }

    private void reject(PackEntry entry) {
        UUID reviewer = fixture.newUser();
        entries.addSpeaker(language, reviewer);
        assertThat(service.review(
                        account(reviewer, Role.CONTRIBUTOR), entry.id(), ReviewVerdict.REJECTED, Optional.empty()))
                .isInstanceOf(Result.Ok.class);
    }

    private void mergePack() {
        publish();
        target.merge();
    }

    /** The vowels a and e, and the spelling "x" for m, in the pack and settled. */
    private PackEntry landedSpelling(User author) {
        confirmed(vowel("a"));
        confirmed(vowel("e"));
        PackEntry x = confirmed(service.save(author, spellingDraft("x", "m")).fold(error -> null, entry -> entry));
        mergePack();
        publish();
        assertThat(state(x).landed()).isTrue();
        return x;
    }

    private void assertOnlyLanded(PackEntry inPack, PackEntry... gone) {
        assertThat(state(inPack).landed()).isTrue();
        for (PackEntry entry : gone) {
            assertThat(state(entry).landed()).isFalse();
        }
    }

    private void assertNothingOld() {
        assertThat(publish()).isEqualTo(Result.ok(new PackPublication.UpToDate()));
    }

    @Test
    void a_rejected_landed_entry_stays_out_of_the_pack_after_it_is_replaced() {
        User author = author();
        PackEntry x = landedSpelling(author);
        confirmed(service.save(author, spellingDraft("y", "m")).fold(error -> null, entry -> entry));
        mergePack();
        publish();
        reject(x);
        reject(x);
        PackEntry pending = replaced(author, x, spellingDraft("x", "a"));

        publish();

        assertThat(target.proposed.getLast()).contains("\"y\"").doesNotContain("\"x\"");
        assertThat(state(pending).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
    }

    @Test
    void a_merged_change_whose_change_was_withdrawn_before_a_run_is_the_landed_entry() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("x", "a")));
        mergePack();
        PackEntry c = replaced(author, b, spellingDraft("x", "e"));
        assertThat(service.withdraw(author, c.id())).isInstanceOf(Result.Ok.class);

        assertNothingOld();

        assertOnlyLanded(b, a, c);
        assertLandedAgain(b);
    }

    @Test
    void a_merged_change_that_was_changed_again_is_the_landed_entry() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("x", "a")));
        mergePack();
        PackEntry c = replaced(author, b, spellingDraft("x", "e"));

        assertNothingOld();

        assertOnlyLanded(b, a, c);
        assertThat(row(c).replaces()).contains(b.id());
        assertThat(service.withdraw(author, c.id())).isInstanceOf(Result.Ok.class);
        assertLandedAgain(b);
        assertNothingOld();
    }

    @Test
    void a_merged_change_whose_change_was_rejected_before_a_run_replaces_the_restored_entry() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("x", "a")));
        mergePack();
        PackEntry c = replaced(author, b, spellingDraft("x", "e"));
        reject(c);

        assertNothingOld();

        assertOnlyLanded(b, a, c);
        assertLandedAgain(b);
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    @Test
    void a_merged_change_of_the_letters_takes_the_restored_entry_out() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("y", "a")));
        mergePack();
        PackEntry c = replaced(author, b, spellingDraft("z", "e"));
        reject(c);

        assertNothingOld();

        assertOnlyLanded(b, a, c);
        assertLandedAgain(b);
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.SUPERSEDED);
    }

    @Test
    void in_a_chain_the_merged_change_stays_until_a_later_one_is_confirmed() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("x", "a")));
        mergePack();
        PackEntry c = confirmed(replaced(author, b, spellingDraft("x", "e")));
        PackEntry d = replaced(author, c, spellingDraft("x", "m"));

        assertNothingOld();

        assertOnlyLanded(b, a, c, d);
        assertThat(row(d).replaces()).contains(b.id());
        reject(d);
        assertLandedAgain(b);
        assertNothingOld();
    }

    @Test
    void a_merged_change_of_the_class_of_a_sound_is_the_landed_entry() {
        User author = author();
        PackEntry a = confirmed(vowel("i"));
        mergePack();
        publish();
        PackEntry b = confirmed(replaced(
                author,
                a,
                new PackEntry.Sound(
                        UUID.randomUUID(),
                        language,
                        submitter,
                        Instant.now(),
                        Optional.empty(),
                        "i",
                        SoundClass.CONSONANT,
                        "word")));
        mergePack();
        PackEntry c = replaced(author, b, draft("i"));
        reject(c);

        assertNothingOld();

        assertOnlyLanded(b, a, c);
    }

    @Test
    void an_entry_stays_out_once_its_successor_has_landed() {
        User author = author();
        PackEntry a = landedSpelling(author);
        PackEntry b = confirmed(replaced(author, a, spellingDraft("y", "a")));
        mergePack();
        publish();

        assertNothingOld();

        assertOnlyLanded(b, a);
    }

    @Test
    void a_rejection_after_the_rows_were_read_is_not_settled_in_that_run() {
        User author = author();
        landedSpelling(author);
        PackEntry b = confirmed(service.save(author, spellingDraft("y", "a")).fold(error -> null, entry -> entry));
        mergePack();
        AtomicReference<Runnable> afterRead = new AtomicReference<>(() -> reject(b));
        var reading = new PackEntryRepo(fixture.jdbc()) {
            @Override
            public List<PackRow> packRows(String code) {
                List<PackRow> rows = super.packRows(code);
                afterRead.getAndSet(() -> {}).run();
                return rows;
            }
        };

        new PackPublisher(
                        reading,
                        new HandRuleRepo(fixture.jdbc()),
                        target,
                        fixture.transactions(),
                        new AdvisoryPackLock(fixture.pool(), Duration.ofSeconds(10)))
                .publish(language);

        assertThat(state(b).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(b).landed()).isFalse();
    }

    private record Outcome<A, B>(A first, B second) {}

    private <A, B> Outcome<A, B> race(Supplier<A> first, Supplier<B> second)
            throws InterruptedException, ExecutionException {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<A> a = executor.submit(() -> after(start, first));
            Future<B> b = executor.submit(() -> after(start, second));
            return new Outcome<>(a.get(), b.get());
        }
    }

    private static <T> T after(CyclicBarrier start, Supplier<T> work)
            throws InterruptedException, BrokenBarrierException, TimeoutException {
        start.await(10, TimeUnit.SECONDS);
        return work.get();
    }

    @Test
    void the_contributors_and_the_borrowed_voice_of_a_language_are_read() {
        entries.saveTerms(submitter, "a book", new Credit.Alias("alias"));
        fixture.newUser();
        vowel("a");

        assertThat(entries.contributors(language))
                .containsExactly(new Contributor(submitter, "a book", new Credit.Alias("alias")));
        assertThat(entries.baseVoice(language)).contains("a-voice");
    }
}
