package werger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import werger.adapters.db.PackEntryRepo;
import werger.domain.EntryView;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.ReviewState;
import werger.domain.Role;
import werger.domain.SoundClass;
import werger.domain.User;
import werger.domain.UserStatus;
import werger.ports.Result;
import werger.service.EntryError;
import werger.service.PackEntryService;
import werger.service.PackPublisher;

/** The service as the application wires it, with only eDeng and the stored entry replaced. */
@SpringBootTest
class LandingCheckWiringTest {
    private static final PackPublisher PUBLISHER = mock(PackPublisher.class);

    @TestBean
    private PublishingWiring.EDeng eDeng;

    static PublishingWiring.EDeng eDeng() {
        return new PublishingWiring.EDeng(Optional.of(PUBLISHER));
    }

    @MockitoBean
    private PackEntryRepo entries;

    @Autowired
    private PackEntryService service;

    @Test
    void a_withdrawal_asks_the_publisher_what_edeng_has_merged() {
        User user = new User(
                UUID.randomUUID(),
                "subject",
                Role.CONTRIBUTOR,
                UserStatus.ACTIVE,
                ZoneId.of("UTC"),
                Optional.empty(),
                Optional.empty(),
                false);
        PackEntry entry = new PackEntry.Sound(
                UUID.randomUUID(), "kmr", user.id(), Instant.now(), Optional.empty(), "a", SoundClass.VOWEL, "av");
        when(entries.find(any())).thenReturn(Optional.of(new EntryView(entry, PackEntryStatus.APPROVED)));
        when(entries.reviewState(entry.id()))
                .thenReturn(Optional.of(new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false)));

        var result = service.withdraw(user, entry.id());

        // The mock checks nothing, so the answer is that eDeng could not be checked.
        assertThat(result).isEqualTo(Result.err(new EntryError.PackUnchecked()));
        verify(PUBLISHER).recordLanded("kmr");
    }
}
