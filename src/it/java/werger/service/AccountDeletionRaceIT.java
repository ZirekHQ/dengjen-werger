package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import werger.adapters.db.InviteRepo;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.adapters.db.PointsRepo;
import werger.adapters.db.PronunciationFixRepo;
import werger.adapters.db.ReviewRepo;
import werger.adapters.db.SubmissionRepo;
import werger.adapters.db.UserRepo;
import werger.adapters.db.WorkItemRepo;
import werger.domain.Credit;
import werger.domain.Language;
import werger.domain.PackEntry;
import werger.domain.PointsLedgerEntry;
import werger.domain.PronunciationFix;
import werger.domain.PronunciationSay;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.Submission;
import werger.domain.TmSegment;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.domain.WorkItem;
import werger.ports.Result;
import werger.ports.SourceError;
import werger.ports.TranslationSource;

/** Overlaps an account deletion with a save of that account. Each side takes the account lock first in turn. */
class AccountDeletionRaceIT {
    private static final Instant NOW = Instant.parse("2026-09-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String ADAPTER = "account-deletion-race-it";

    enum Save {
        CLAIM,
        SUBMIT,
        REVIEW,
        FIX_SUBMIT,
        FIX_REVIEW,
        TERMS,
        LANGUAGE,
        ENTRY_SAVE,
        ENTRY_CHANGE,
        ENTRY_WITHDRAW,
        ENTRY_REVIEW,
        ENTRY_OVERRIDE,
        INVITE,
        ACCEPT
    }

    private record Attempt(Callable<Result<?, ?>> save, Object refusal) {}

    private ItFixture db;
    private WorkItemRepo workItems;
    private PackEntryRepo entries;
    private AccountGuard accounts;
    private PackEntryService packs;
    private AccountDeletionService deletions;
    private String language;

    @BeforeEach
    void connect() {
        db = ItFixture.open(ADAPTER);
        workItems = new WorkItemRepo(db.jdbc());
        entries = new PackEntryRepo(db.jdbc());
        accounts = new AccountGuard(new UserRepo(db.jdbc()), db.transactions());
        packs = new PackEntryService(entries, accounts, CLOCK);
        deletions = new AccountDeletionService(
                new UserRepo(db.jdbc()), workItems, db.transactions(), entries, changed -> {}, subject -> true);
        language = db.newLanguage();
    }

    @AfterEach
    void cleanUp() {
        if (db != null) {
            db.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Save.class)
    void aSaveThatWaitsForTheDeletionIsRefusedAndStoresNothing(Save family) throws Exception {
        User user = volunteer();
        Attempt attempt = attempt(family, user);
        Map<String, Object> before = history(user);

        Result<?, ?> result = whileHeld(() -> deletions.delete(user), attempt.save());

        assertThat(result).isEqualTo(Result.err(attempt.refusal()));
        assertThat(history(user)).isEqualTo(before);
        assertNothingLeftOf(user);
    }

    @ParameterizedTest
    @EnumSource(Save.class)
    void aDeletionWaitsForARunningSaveAndThenClearsIt(Save family) throws Exception {
        User user = volunteer();
        Attempt attempt = attempt(family, user);

        Result<DeletionError, SignInRecordState> deleted = whileHeld(
                () -> assertThat(call(attempt.save())).isInstanceOf(Result.Ok.class), () -> deletions.delete(user));

        assertThat(deleted).isEqualTo(Result.ok(SignInRecordState.REMOVED));
        assertNothingLeftOf(user);
    }

    @Test
    void aDeletionOfTheAuthorWaitsForAReviewThatPaysThem() throws Exception {
        User author = volunteer();
        User reviewer = volunteer();
        Submission submission = db.pendingSubmission(author.id(), NOW);
        CompletableFuture<Integer> paying = new CompletableFuture<>();
        CompletableFuture<Void> mayPay = new CompletableFuture<>();
        PointsRepo slow = new PointsRepo(db.jdbc()) {
            @Override
            public boolean award(PointsLedgerEntry entry) {
                paying.complete(db.jdbc().queryForObject("select pg_backend_pid()", Integer.class));
                mayPay.join();
                return super.award(entry);
            }
        };

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var review = executor.submit(() -> reviews(slow)
                    .review(submission, reviewer.id(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty()));
            Future<Result<DeletionError, SignInRecordState>> deletion;
            try {
                int reviewing = paying.get(10, TimeUnit.SECONDS);
                deletion = executor.submit(() -> deletions.delete(author));
                awaitBlockedBy(reviewing, deletion);
            } finally {
                mayPay.complete(null);
            }
            assertThat(review.get(10, TimeUnit.SECONDS)).isInstanceOf(Result.Ok.class);
            assertThat(deletion.get(10, TimeUnit.SECONDS)).isEqualTo(Result.ok(SignInRecordState.REMOVED));
        }
        assertThat(db.statusOf(submission.workItem())).isEqualTo("awaiting_countersign");
        assertThat(count("select count(*) from points_ledger where user_id = ?", author.id()))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(ReviewVerdict.class)
    void aReviewThatWaitsForTheDeletionOfItsAuthorFindsNothingToDecide(ReviewVerdict verdict) throws Exception {
        User author = volunteer();
        User reviewer = volunteer();
        Submission submission = db.pendingSubmission(author.id(), NOW);

        var result = whileHeld(
                () -> deletions.delete(author),
                () -> reviews(new PointsRepo(db.jdbc()))
                        .review(submission, reviewer.id(), Role.CONTRIBUTOR, verdict, Optional.empty()));

        assertThat(result).isEqualTo(Result.err(new ReviewError.AlreadyDecided()));
        assertThat(db.statusOf(submission.workItem())).isEqualTo("available");
        assertThat(count("select count(*) from reviews where submission_id = ?", submission.id()))
                .isZero();
        assertThat(count("select count(*) from points_ledger where submission_id = ?", submission.id()))
                .isZero();
        assertThat(count(
                        "select count(*) from work_items where id = ? and revision_submitter is not null",
                        submission.workItem()))
                .isZero();
    }

    private void awaitBlockedBy(int backend, Future<?> waiter) {
        Instant deadline = Instant.now().plusSeconds(10);
        String blocked =
                "select exists (select 1 from pg_locks " + "where not granted and ? = any(pg_blocking_pids(pid)))";
        while (!db.jdbc().queryForObject(blocked, Boolean.class, backend)) {
            assertThat(waiter.isDone() || Instant.now().isAfter(deadline)).isFalse();
            Thread.onSpinWait();
        }
    }

    /** Commits {@code first} only once {@code second}, on another connection, waits for its locks. */
    private <T> T whileHeld(Runnable first, Callable<T> second) throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<T> waiting = db.transactions().execute(_ -> {
                first.run();
                Future<T> later = executor.submit(second);
                db.awaitBlockedByThisTransaction(later);
                return later;
            });
            return waiting.get(10, TimeUnit.SECONDS);
        }
    }

    private static Result<?, ?> call(Callable<Result<?, ?>> save) {
        try {
            return save.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private User volunteer(Role role) {
        User user = new User(
                db.newUser(),
                "unused",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        db.jdbc().update("update users set email = 'a@example.com' where id = ?", user.id());
        entries.saveTerms(user.id(), "my own speech", new Credit.Named("Rojda"));
        return user;
    }

    private User volunteer() {
        return volunteer(Role.CONTRIBUTOR);
    }

    private User speaker(Role role) {
        User user = volunteer(role);
        entries.addSpeaker(language, user.id());
        return user;
    }

    /** Prepares what the save needs while {@code user} still has an account, and returns the save. */
    private Attempt attempt(Save family, User user) {
        return switch (family) {
            case CLAIM, SUBMIT, REVIEW -> translation(family, user);
            case FIX_SUBMIT, FIX_REVIEW -> pronunciation(family, user);
            case TERMS, LANGUAGE, ENTRY_SAVE, ENTRY_CHANGE, ENTRY_WITHDRAW -> ownPack(family, user);
            case ENTRY_REVIEW, ENTRY_OVERRIDE, INVITE, ACCEPT -> sharedPack(family, user);
        };
    }

    private Attempt translation(Save family, User user) {
        if (family == Save.REVIEW) {
            Submission other = db.pendingSubmission(volunteer().id(), NOW);
            return new Attempt(
                    () -> reviews(new PointsRepo(db.jdbc()))
                            .review(other, user.id(), Role.CONTRIBUTOR, ReviewVerdict.APPROVED, Optional.empty()),
                    new ReviewError.AccountDeleted());
        }
        WorkItem item = workItems.find(db.newItem()).orElseThrow();
        if (family == Save.CLAIM) {
            LeaseService leases = new LeaseService(workItems, accounts, CLOCK);
            return new Attempt(() -> leases.leaseNext(List.of(item), user.id()), new LeaseError.AccountDeleted());
        }
        workItems.tryLease(item.id(), user.id(), NOW.plusSeconds(1800));
        SubmissionService service = new SubmissionService(workItems, new SubmissionRepo(db.jdbc()), accounts, CLOCK);
        return new Attempt(() -> service.submit(item, user.id(), "Silav"), new SubmitError.AccountDeleted());
    }

    private Attempt pronunciation(Save family, User user) {
        PronunciationFixRepo fixes = new PronunciationFixRepo(db.jdbc());
        PronunciationFixService service = new PronunciationFixService(fixes, accounts, CLOCK);
        if (family == Save.FIX_SUBMIT) {
            return new Attempt(
                    () -> service.submit("kmr", "silav", "si lav", Optional.of("a note"), user.id()),
                    new LexiconRowError.AccountDeleted());
        }
        PronunciationFix other = fixes.insert(new PronunciationFix(
                UUID.randomUUID(),
                "kmr",
                "silav",
                new PronunciationSay.Respelling("si lav"),
                Optional.empty(),
                volunteer().id(),
                NOW));
        return new Attempt(
                () -> service.review(other, user.id(), ReviewVerdict.APPROVED, Optional.of("good")),
                new ReviewError.AccountDeleted());
    }

    private Attempt ownPack(Save family, User user) {
        Object refusal = new EntryError.AccountDeleted();
        entries.addSpeaker(language, user.id());
        return switch (family) {
            case TERMS ->
                new Attempt(() -> packs.acceptTerms(user, "new sources", new Credit.Alias("Newroz")), refusal);
            case LANGUAGE ->
                new Attempt(() -> packs.addLanguage(user, new Language("x-" + ADAPTER + user.id(), "x")), refusal);
            case ENTRY_SAVE -> new Attempt(() -> packs.save(user, sound(user, "a")), refusal);
            case ENTRY_CHANGE -> {
                UUID id = saved(user);
                yield new Attempt(() -> packs.replace(user, id, sound(user, "e")), refusal);
            }
            default -> {
                UUID id = saved(user);
                yield new Attempt(() -> packs.withdraw(user, id), refusal);
            }
        };
    }

    private Attempt sharedPack(Save family, User user) {
        User author = speaker(Role.CONTRIBUTOR);
        InviteService invites =
                new InviteService(new InviteRepo(db.jdbc()), entries, accounts, CLOCK, "http://localhost:8080");
        return switch (family) {
            case ENTRY_REVIEW -> {
                UUID id = saved(author);
                entries.addSpeaker(language, user.id());
                yield new Attempt(
                        () -> packs.review(user, id, ReviewVerdict.APPROVED, Optional.of("good")),
                        new EntryError.AccountDeleted());
            }
            case ENTRY_OVERRIDE -> {
                UUID id = saved(author);
                User maintainer = new User(
                        user.id(),
                        user.authProviderRef(),
                        Role.MAINTAINER,
                        user.status(),
                        user.timezone(),
                        user.commitment(),
                        user.email(),
                        user.emailOptIn());
                yield new Attempt(() -> packs.override(maintainer, id), new EntryError.AccountDeleted());
            }
            case INVITE -> {
                entries.addSpeaker(language, user.id());
                yield new Attempt(() -> invites.invite(user, language), new InviteError.AccountDeleted());
            }
            default -> {
                String token = invites.invite(author, language)
                        .fold(error -> "", link -> link.getQuery().substring("invite=".length()));
                yield new Attempt(() -> invites.accept(user, token), new InviteError.AccountDeleted());
            }
        };
    }

    private PackEntry sound(User by, String symbol) {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                by.id(),
                Instant.EPOCH,
                Optional.of("a note"),
                symbol,
                SoundClass.VOWEL,
                "av");
    }

    private UUID saved(User by) {
        return packs.save(by, sound(by, "a")).fold(error -> null, PackEntry::id);
    }

    private ReviewService reviews(PointsRepo points) {
        return new ReviewService(
                workItems,
                new SubmissionRepo(db.jdbc()),
                new ReviewRepo(db.jdbc()),
                points,
                new ApprovalService(new NoUpstream(), workItems, CLOCK),
                accounts,
                CLOCK);
    }

    private static final class NoUpstream implements TranslationSource {
        @Override
        public String adapterName() {
            return ADAPTER;
        }

        @Override
        public List<WorkItem> fetchWorkItems(Language language) {
            return List.of();
        }

        @Override
        public List<TmSegment> fetchMemory(Language language) {
            return List.of();
        }

        @Override
        public Result<SourceError, Void> submit(WorkItem item, String translation) {
            return Result.ok(null);
        }
    }

    /** Everything a save can add or change under this account, apart from what a deletion itself changes. */
    private Map<String, Object> history(User user) {
        return db.jdbc().queryForMap("""
                select
                  (select count(*) from submissions where submitter_id = u.id) as submissions,
                  (select count(*) from reviews where reviewer_id = u.id) as reviews,
                  (select count(*) from points_ledger where user_id = u.id) as points,
                  (select count(*) from pronunciation_fixes where submitter_id = u.id) as fixes,
                  (select count(*) from pronunciation_fix_reviews where reviewer_id = u.id) as fix_reviews,
                  (select count(*) from pack_entries where submitter_id = u.id) as entries,
                  (select count(*) from pack_entry_reviews where reviewer_id = u.id) as entry_reviews,
                  (select string_agg(concat_ws(' ', status, overridden_by, review_round), ',' order by id)
                     from pack_entries where language_code = ?) as entry_states,
                  (select count(*) from languages where created_by = u.id) as languages,
                  (select count(*) from language_speakers where user_id = u.id) as speaks,
                  (select count(*) from language_invites where inviter_id = u.id or accepted_by = u.id) as invites,
                  (select sources from volunteer_terms where user_id = u.id) as sources
                from users u where u.id = ?
                """, language, user.id());
    }

    private void assertNothingLeftOf(User user) {
        assertThat(count("""
                select count(*) from work_items w
                left join submissions s on s.id = w.pending_submission_id
                where (w.status = 'in_progress' and w.leased_by = ?)
                   or (w.status = 'pending_review' and s.submitter_id = ?)
                   or (w.status = 'revision_pending' and w.revision_submitter = ?)
                """, user.id(), user.id(), user.id())).isZero();
        assertThat(count("""
                select count(*) from volunteer_terms
                where user_id = ? and (credit_kind <> 'none' or credit_text is not null)
                """, user.id())).isZero();
        assertThat(count(
                        "select count(*) from users where id = ? and status = 'deleted' and email is null "
                                + "and auth_provider_ref is null",
                        user.id()))
                .isEqualTo(1);
    }

    private long count(String sql, Object... args) {
        return db.jdbc().queryForObject(sql, Long.class, args);
    }
}
