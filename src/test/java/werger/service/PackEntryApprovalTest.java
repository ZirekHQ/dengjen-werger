package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import werger.adapters.db.PackEntryRepo;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;

class PackEntryApprovalTest {
    private final PackEntry entry = PackEntries.vowel("a");
    private final User reviewer = user(Role.CONTRIBUTOR);
    private final User maintainer = user(Role.MAINTAINER);
    private final PackEntryRepo repo = mock(PackEntryRepo.class);
    private final List<String> events = new ArrayList<>();
    private final PackEntryService service = new PackEntryService(
            repo,
            NoTransactions.accounts(NoTransactions.recording(events)),
            Clock.systemUTC(),
            language -> events.add("changed " + language));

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

    @BeforeEach
    void aWaitingEntry() {
        when(repo.find(entry.id())).thenReturn(Optional.of(view()));
        when(repo.reviewState(entry.id()))
                .thenReturn(Optional.of(new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 1, false)));
        when(repo.isSpeaker("zxx", reviewer.id())).thenReturn(true);
        when(repo.hasTerms(maintainer.id())).thenReturn(true);
        when(repo.addReview(any(), anyInt(), any(), any(), any())).thenReturn(true);
        when(repo.move(any(), any(), any())).thenReturn(true);
        when(repo.supersede(any())).thenReturn(true);
        when(repo.insertIfFree(any())).thenReturn(true);
        when(repo.withdraw(any())).thenReturn(true);
        when(repo.landedBehind(any())).thenReturn(Optional.empty());
        when(repo.holderOfLandedKey(any())).thenReturn(Optional.empty());
        when(repo.restoreLanded(any())).thenReturn(true);
    }

    private EntryView view() {
        return new EntryView(entry, PackEntryStatus.PENDING_REVIEW);
    }

    private void assertChangedAfterCommit() {
        assertThat(events).containsExactly("begin", "commit", "changed zxx");
    }

    @Test
    void an_approval_asks_for_a_publication_of_the_language_after_the_commit() {
        service.review(reviewer, entry.id(), ReviewVerdict.APPROVED, Optional.empty());

        assertChangedAfterCommit();
    }

    @Test
    void a_rejection_asks_too() {
        service.review(reviewer, entry.id(), ReviewVerdict.REJECTED, Optional.empty());

        assertChangedAfterCommit();
    }

    @Test
    void an_override_asks_for_a_publication_of_the_language() {
        service.override(maintainer, entry.id());

        assertChangedAfterCommit();
    }

    @Test
    void a_withdrawal_asks_for_a_publication_of_the_language() {
        service.withdraw(maintainer, entry.id());

        assertChangedAfterCommit();
    }

    @Test
    void a_replacement_is_recorded_and_asks_for_a_publication_of_the_language() {
        Result<EntryError, PackEntry> saved = service.replace(maintainer, entry.id(), PackEntries.vowel("e"));

        PackEntry change = saved.fold(error -> null, stored -> stored);
        verify(repo).recordReplacement(change.id(), entry.id());
        assertChangedAfterCommit();
    }

    @Test
    void a_refused_change_asks_for_nothing() {
        when(repo.move(any(), any(), any())).thenReturn(false);
        when(repo.withdraw(any())).thenReturn(false);

        service.review(reviewer, entry.id(), ReviewVerdict.APPROVED, Optional.empty());
        service.override(maintainer, entry.id());
        service.withdraw(maintainer, entry.id());

        assertThat(events).doesNotContain("changed zxx");
    }

    @Test
    void a_stored_verdict_is_answered_when_the_entry_cannot_be_read_after_the_commit() {
        when(repo.find(entry.id())).thenAnswer(invocation -> {
            if (events.contains("commit")) {
                throw new DataAccessResourceFailureException("gone");
            }
            return Optional.of(view());
        });

        Result<EntryError, PackEntryStatus> verdict =
                service.review(reviewer, entry.id(), ReviewVerdict.APPROVED, Optional.empty());

        assertThat(verdict).isEqualTo(Result.ok(PackEntryStatus.APPROVED));
        assertChangedAfterCommit();
    }
}
