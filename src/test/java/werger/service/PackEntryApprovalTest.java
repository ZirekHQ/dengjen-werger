package werger.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.PackEntryRepo;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.ReviewVerdict;
import werger.domain.Role;
import werger.domain.User;
import werger.domain.UserStatus;

class PackEntryApprovalTest {
    private final PackEntry entry = PackEntries.vowel("a");
    private final User reviewer = user(Role.CONTRIBUTOR);
    private final User maintainer = user(Role.MAINTAINER);
    private final PackEntryRepo repo = mock(PackEntryRepo.class);
    private final List<String> approved = new ArrayList<>();
    private final PackEntryService service =
            new PackEntryService(repo, NoTransactions.template(), Clock.systemUTC(), approved::add);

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
        when(repo.find(entry.id())).thenReturn(Optional.of(new EntryView(entry, PackEntryStatus.PENDING_REVIEW)));
        when(repo.reviewState(entry.id()))
                .thenReturn(Optional.of(new ReviewState(PackEntryStatus.PENDING_REVIEW, Optional.empty(), 1, false)));
        when(repo.isSpeaker("zxx", reviewer.id())).thenReturn(true);
        when(repo.addReview(any(), anyInt(), any(), any(), any())).thenReturn(true);
        when(repo.move(any(), any(), any())).thenReturn(true);
        when(repo.holderOfLandedKey(any())).thenReturn(Optional.empty());
        when(repo.restoreLanded(any())).thenReturn(true);
    }

    @Test
    void an_approval_asks_for_a_publication_of_the_language() {
        service.review(reviewer, entry.id(), ReviewVerdict.APPROVED, Optional.empty());

        assertThat(approved).containsExactly("zxx");
    }

    @Test
    void an_override_asks_for_a_publication_of_the_language() {
        service.override(maintainer, entry.id());

        assertThat(approved).containsExactly("zxx");
    }

    @Test
    void a_rejection_or_a_refused_verdict_asks_for_nothing() {
        service.review(reviewer, entry.id(), ReviewVerdict.REJECTED, Optional.empty());
        when(repo.move(any(), any(), any())).thenReturn(false);
        service.review(reviewer, entry.id(), ReviewVerdict.APPROVED, Optional.empty());
        service.override(maintainer, entry.id());

        assertThat(approved).isEmpty();
    }
}
