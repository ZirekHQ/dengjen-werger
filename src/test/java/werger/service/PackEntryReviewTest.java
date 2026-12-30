package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.PackEntryRepo;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class PackEntryReviewTest {
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
    private static final User SUBMITTER = user(Role.CONTRIBUTOR);
    private static final User SECOND = user(Role.CONTRIBUTOR);
    private static final User THIRD = user(Role.CONTRIBUTOR);
    private static final User STRANGER = user(Role.CONTRIBUTOR);
    private static final User MAINTAINER = user(Role.MAINTAINER);

    /** In memory; the SQL and the races are proven against Postgres in the integration tests. */
    private static final class StubReviews extends PackEntryRepo {
        final Map<UUID, ReviewState> states = new LinkedHashMap<>();
        final Map<UUID, PackEntry> rows = new LinkedHashMap<>();
        final Set<UUID> speakers = new LinkedHashSet<>();
        final List<String> reviews = new ArrayList<>();
        final List<String> comments = new ArrayList<>();
        final List<UUID> restored = new ArrayList<>();
        final Map<UUID, ReviewVerdict> latest = new LinkedHashMap<>();
        final Map<UUID, UUID> replacements = new LinkedHashMap<>();
        final Map<UUID, UUID> standIns = new LinkedHashMap<>();
        final Map<UUID, PackEntryStatus> supersededFrom = new LinkedHashMap<>();
        Optional<UUID> holder = Optional.empty();

        StubReviews() {
            super(new JdbcTemplate());
        }

        @Override
        public Optional<EntryView> find(UUID id) {
            return Optional.ofNullable(rows.get(id))
                    .map(entry -> new EntryView(entry, states.get(id).status()));
        }

        @Override
        public boolean isSpeaker(String language, UUID user) {
            return speakers.contains(user);
        }

        @Override
        public Optional<ReviewState> reviewState(UUID id) {
            return Optional.ofNullable(states.get(id));
        }

        @Override
        public boolean addReview(UUID id, int round, UUID reviewer, ReviewVerdict verdict, Optional<String> comment) {
            boolean taken = reviews.contains(id + " round " + round) || reviews.contains(id + " by " + reviewer);
            if (!taken) {
                reviews.add(id + " round " + round);
                reviews.add(id + " by " + reviewer);
                comment.ifPresent(comments::add);
                latest.put(id, verdict);
            }
            return !taken;
        }

        @Override
        public boolean lastVerdictRejects(UUID id) {
            return latest.get(id) == ReviewVerdict.REJECTED;
        }

        @Override
        public boolean move(UUID id, ReviewState from, ReviewState to) {
            return states.replace(id, from, to);
        }

        @Override
        public boolean restoreLanded(UUID standIn) {
            restored.add(standIn);
            if (holder.isEmpty() && standIns.containsKey(standIn)) {
                UUID old = standIns.remove(standIn);
                states.put(old, withStatus(old, supersededFrom.remove(old)));
            }
            return holder.isEmpty();
        }

        @Override
        public boolean hasTerms(UUID user) {
            return true;
        }

        @Override
        public boolean insertIfFree(PackEntry entry) {
            rows.put(entry.id(), entry);
            states.put(entry.id(), new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 1, false));
            return true;
        }

        @Override
        public Optional<UUID> landedBehind(UUID id) {
            return states.get(id).landed() ? Optional.of(id) : Optional.ofNullable(standIns.get(id));
        }

        @Override
        public void standFor(UUID id, UUID landed) {
            standIns.put(id, landed);
        }

        @Override
        public void recordReplacement(UUID id, UUID replaced) {
            replacements.put(id, replaced);
        }

        @Override
        public Set<UUID> authorsOf(List<UUID> ids) {
            return ids.stream()
                    .flatMap(id -> Stream.iterate(id, Objects::nonNull, replacements::get))
                    .map(id -> rows.get(id).submitter())
                    .collect(Collectors.toSet());
        }

        @Override
        public boolean supersede(UUID id) {
            supersededFrom.put(id, states.get(id).status());
            states.put(id, withStatus(id, PackEntryStatus.SUPERSEDED));
            return true;
        }

        @Override
        public boolean withdraw(UUID id) {
            return !states.get(id).landed() && supersede(id);
        }

        private ReviewState withStatus(UUID id, PackEntryStatus status) {
            ReviewState state = states.get(id);
            return new ReviewState(status, state.overriddenBy(), state.round(), state.landed());
        }

        @Override
        public Optional<UUID> holderOfLandedKey(UUID standIn) {
            return holder;
        }

        @Override
        public Optional<EntryView> oldestPendingFor(String language, UUID reviewer) {
            return rows.keySet().stream().findFirst().flatMap(this::find);
        }
    }

    private final StubReviews repo = new StubReviews();
    private final PackEntryService service =
            new PackEntryService(repo, NoTransactions.accounts(), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void a_comment_with_an_email_address_is_refused_and_no_review_is_stored() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(service.review(SECOND, id, ReviewVerdict.APPROVED, Optional.of("ask me@example.org")))
                .isEqualTo(Result.err(new EntryError.EmailAddress("comment")));
        assertThat(repo.reviews).isEmpty();
        assertThat(service.review(SECOND, id, ReviewVerdict.APPROVED, Optional.of("good")))
                .isInstanceOf(Result.Ok.class);
    }

    @BeforeEach
    void addSpeakers() {
        repo.speakers.addAll(List.of(SUBMITTER.id(), SECOND.id(), THIRD.id()));
    }

    private static User user(Role role) {
        return new User(
                UUID.randomUUID(),
                "subject",
                role,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
    }

    private UUID entry(PackEntryStatus status, boolean oneSpeaker) {
        UUID id = UUID.randomUUID();
        repo.rows.put(
                id,
                new PackEntry.Sound(
                        id, "kmr", SUBMITTER.id(), NOW, Optional.empty(), "ş", SoundClass.CONSONANT, "şev"));
        repo.states.put(
                id, state(status, oneSpeaker ? Optional.of(MAINTAINER.id()) : Optional.empty(), 1, isLanded(status)));
        return id;
    }

    private static boolean isLanded(PackEntryStatus status) {
        return status == PackEntryStatus.LANDED;
    }

    private static ReviewState state(PackEntryStatus status, Optional<UUID> overriddenBy, int round, boolean landed) {
        return new ReviewState(status, overriddenBy, round, landed);
    }

    private static ReviewState unmarked(PackEntryStatus status, int round, boolean landed) {
        return state(status, Optional.empty(), round, landed);
    }

    /** A landed entry that a second speaker reopened. */
    private UUID reopenedLanded() {
        UUID id = entry(PackEntryStatus.LANDED, true);
        reject(SECOND, id);
        return id;
    }

    private static PackEntry draft() {
        return new PackEntry.Sound(
                UUID.randomUUID(),
                "kmr",
                UUID.randomUUID(),
                Instant.EPOCH,
                Optional.empty(),
                "s",
                SoundClass.CONSONANT,
                "sê");
    }

    private UUID replaced(UUID old) {
        return service.replace(SUBMITTER, old, draft()).fold(error -> null, PackEntry::id);
    }

    @Test
    void a_maintainer_cannot_settle_their_own_override() {
        repo.speakers.add(MAINTAINER.id());
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);
        service.override(MAINTAINER, id);

        assertThat(approve(MAINTAINER, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(reject(MAINTAINER, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(repo.reviews).isEmpty();
    }

    @Test
    void the_maintainer_reviews_a_reopened_entry_like_any_speaker() {
        repo.speakers.add(MAINTAINER.id());
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);
        service.override(MAINTAINER, id);
        reject(SECOND, id);

        assertThat(approve(MAINTAINER, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
    }

    @Test
    void a_reopened_landed_entry_is_not_withdrawn() {
        UUID id = reopenedLanded();

        assertThat(service.withdraw(SUBMITTER, id)).isEqualTo(Result.err(new EntryError.Conflict()));
    }

    @Test
    void rejecting_a_change_of_a_reopened_landed_entry_gives_it_back_as_it_was() {
        UUID old = reopenedLanded();

        assertThat(reject(THIRD, replaced(old))).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(repo.states.get(old)).isEqualTo(unmarked(PackEntryStatus.PENDING_REVIEW, 2, true));
    }

    @Test
    void withdrawing_a_change_of_a_reopened_landed_entry_gives_it_back_as_it_was() {
        UUID old = reopenedLanded();

        assertThat(service.withdraw(SUBMITTER, replaced(old))).isInstanceOf(Result.Ok.class);
        assertThat(repo.states.get(old)).isEqualTo(unmarked(PackEntryStatus.PENDING_REVIEW, 2, true));
    }

    @Test
    void approving_a_reopened_landed_entry_lands_it_again() {
        UUID id = reopenedLanded();

        assertThat(approve(THIRD, id)).isEqualTo(Result.ok(PackEntryStatus.LANDED));
        assertThat(repo.states.get(id)).isEqualTo(unmarked(PackEntryStatus.LANDED, 2, true));
    }

    @Test
    void a_maintainer_does_not_confirm_alone_a_rejected_entry() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);
        service.override(MAINTAINER, id);
        reject(SECOND, id);

        assertThat(service.override(MAINTAINER, id)).isEqualTo(Result.err(new EntryError.RejectedBySpeaker()));
        assertThat(repo.states.get(id)).isEqualTo(unmarked(PackEntryStatus.PENDING_REVIEW, 2, false));
    }

    @Test
    void a_second_rejection_of_a_reopened_landed_entry_rejects_it() {
        UUID id = reopenedLanded();

        assertThat(reject(THIRD, id)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(repo.states.get(id)).isEqualTo(unmarked(PackEntryStatus.REJECTED, 2, true));
    }

    private Result<EntryError, PackEntryStatus> review(User by, UUID id, ReviewVerdict verdict) {
        return service.review(by, id, verdict, Optional.empty());
    }

    private Result<EntryError, PackEntryStatus> approve(User by, UUID id) {
        return review(by, id, ReviewVerdict.APPROVED);
    }

    private Result<EntryError, PackEntryStatus> reject(User by, UUID id) {
        return review(by, id, ReviewVerdict.REJECTED);
    }

    @Test
    void speaker_never_reviews_their_own_entry() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(approve(SUBMITTER, id)).isEqualTo(Result.err(new EntryError.OwnEntry()));
        assertThat(repo.reviews).isEmpty();
    }

    @Test
    void reviewer_must_be_a_speaker_of_the_language() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(approve(STRANGER, id)).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(approve(MAINTAINER, id)).isEqualTo(Result.err(new EntryError.NotASpeaker()));
        assertThat(repo.reviews).isEmpty();
    }

    @Test
    void approve_sets_approved() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        var result = service.review(SECOND, id, ReviewVerdict.APPROVED, Optional.of("good"));

        assertThat(result).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertThat(repo.states.get(id)).isEqualTo(unmarked(PackEntryStatus.APPROVED, 1, false));
        assertThat(repo.comments).containsExactly("good");
    }

    @Test
    void reject_sets_rejected_and_restores_what_the_entry_changed() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(reject(SECOND, id)).isEqualTo(Result.ok(PackEntryStatus.REJECTED));
        assertThat(repo.restored).containsExactly(id);
    }

    @Test
    void a_rejection_names_the_entry_that_holds_the_landed_key() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);
        UUID holder = UUID.randomUUID();
        repo.holder = Optional.of(holder);

        assertThat(reject(SECOND, id)).isEqualTo(Result.err(new EntryError.KeyTaken(holder)));
    }

    @Test
    void override_needs_the_maintainer_role_and_sets_one_speaker() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(service.override(SECOND, id)).isEqualTo(Result.err(new EntryError.NotMaintainer()));
        assertThat(service.override(MAINTAINER, id)).isEqualTo(Result.ok(PackEntryStatus.ONE_SPEAKER));
        assertThat(repo.states.get(id))
                .isEqualTo(state(PackEntryStatus.ONE_SPEAKER, Optional.of(MAINTAINER.id()), 1, false));
        assertThat(repo.reviews).isEmpty();
    }

    @Test
    void override_applies_only_to_a_waiting_entry() {
        for (PackEntryStatus status : PackEntryStatus.values()) {
            if (status != PackEntryStatus.PENDING_REVIEW) {
                UUID id = entry(status, false);
                assertThat(service.override(MAINTAINER, id)).isEqualTo(Result.err(new EntryError.Conflict()));
            }
        }
        assertThat(service.override(MAINTAINER, UUID.randomUUID())).isEqualTo(Result.err(new EntryError.NotFound()));
    }

    @Test
    void second_speaker_confirms_a_one_speaker_entry() {
        UUID waiting = entry(PackEntryStatus.ONE_SPEAKER, true);
        UUID landed = entry(PackEntryStatus.LANDED, true);

        assertThat(approve(SECOND, waiting)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertThat(approve(SECOND, landed)).isEqualTo(Result.ok(PackEntryStatus.LANDED));
        assertThat(repo.states.get(waiting)).isEqualTo(unmarked(PackEntryStatus.APPROVED, 1, false));
        assertThat(repo.states.get(landed)).isEqualTo(unmarked(PackEntryStatus.LANDED, 1, true));
    }

    @Test
    void second_speaker_reopens_a_one_speaker_entry() {
        UUID waiting = entry(PackEntryStatus.ONE_SPEAKER, true);
        UUID landed = entry(PackEntryStatus.LANDED, true);

        assertThat(reject(SECOND, waiting)).isEqualTo(Result.ok(PackEntryStatus.PENDING_REVIEW));
        assertThat(reject(SECOND, landed)).isEqualTo(Result.ok(PackEntryStatus.PENDING_REVIEW));
        assertThat(repo.states.get(waiting)).isEqualTo(unmarked(PackEntryStatus.PENDING_REVIEW, 2, false));
        assertThat(repo.states.get(landed)).isEqualTo(unmarked(PackEntryStatus.PENDING_REVIEW, 2, true));
        assertThat(repo.restored).isEmpty();
    }

    @Test
    void a_reopened_entry_takes_a_verdict_only_from_another_speaker() {
        UUID id = entry(PackEntryStatus.ONE_SPEAKER, true);
        reject(SECOND, id);

        assertThat(approve(SECOND, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        assertThat(approve(THIRD, id)).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
    }

    @Test
    void a_decided_entry_refuses_a_review() {
        for (UUID id : List.of(
                entry(PackEntryStatus.APPROVED, false),
                entry(PackEntryStatus.LANDED, false),
                entry(PackEntryStatus.REJECTED, false),
                entry(PackEntryStatus.SUPERSEDED, false))) {
            assertThat(approve(SECOND, id)).isEqualTo(Result.err(new EntryError.Conflict()));
        }
        assertThat(repo.reviews).isEmpty();
    }

    @Test
    void an_unknown_entry_is_not_found() {
        assertThat(approve(SECOND, UUID.randomUUID())).isEqualTo(Result.err(new EntryError.NotFound()));
    }

    @Test
    void only_a_speaker_gets_an_entry_to_review() {
        UUID id = entry(PackEntryStatus.PENDING_REVIEW, false);

        assertThat(service.nextForReview(STRANGER, "kmr")).isEmpty();
        assertThat(service.nextForReview(SECOND, "kmr"))
                .map(view -> view.entry().id())
                .contains(id);
    }
}
