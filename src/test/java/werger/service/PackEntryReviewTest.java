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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
            }
            return !taken;
        }

        @Override
        public boolean move(UUID id, ReviewState from, ReviewState to) {
            return states.replace(id, from, to);
        }

        @Override
        public boolean restoreLanded(UUID standIn) {
            restored.add(standIn);
            return holder.isEmpty();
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
            new PackEntryService(repo, NoTransactions.template(), Clock.fixed(NOW, ZoneOffset.UTC));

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
        repo.states.put(id, new ReviewState(status, oneSpeaker, 1));
        return id;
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
        assertThat(repo.states.get(id)).isEqualTo(new ReviewState(PackEntryStatus.APPROVED, false, 1));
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
        assertThat(repo.states.get(id)).isEqualTo(new ReviewState(PackEntryStatus.ONE_SPEAKER, true, 1));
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
        assertThat(repo.states.get(waiting)).isEqualTo(new ReviewState(PackEntryStatus.APPROVED, false, 1));
        assertThat(repo.states.get(landed)).isEqualTo(new ReviewState(PackEntryStatus.LANDED, false, 1));
    }

    @Test
    void second_speaker_reopens_a_one_speaker_entry() {
        for (UUID id : List.of(entry(PackEntryStatus.ONE_SPEAKER, true), entry(PackEntryStatus.LANDED, true))) {
            assertThat(reject(SECOND, id)).isEqualTo(Result.ok(PackEntryStatus.PENDING_REVIEW));
            assertThat(repo.states.get(id)).isEqualTo(new ReviewState(PackEntryStatus.PENDING_REVIEW, false, 2));
        }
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
