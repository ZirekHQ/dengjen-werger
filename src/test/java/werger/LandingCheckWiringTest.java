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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
import werger.service.LandingCheck;
import werger.service.PackEntryService;
import werger.service.PackPublisher;

/** The service as the application wires it, with only eDeng, the stored entry and the publishing runs replaced. */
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

    /** Replaced because the sweep at the start would call the mocked store from another thread. */
    @MockitoBean
    private Consumer<String> packPublishing;

    @Autowired
    private PackEntryService service;

    @Autowired
    private LandingCheck check;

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

    @Test
    void a_withdrawal_asks_the_publisher_what_a_hand_edited_file_holds() {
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
                UUID.randomUUID(), "zza", user.id(), Instant.now(), Optional.empty(), "a", SoundClass.VOWEL, "av");
        when(entries.find(any())).thenReturn(Optional.of(new EntryView(entry, PackEntryStatus.APPROVED)));
        when(entries.reviewState(entry.id()))
                .thenReturn(Optional.of(new ReviewState(PackEntryStatus.APPROVED, Optional.empty(), 1, false)));
        when(PUBLISHER.recordLanded("zza")).thenReturn(true);
        when(PUBLISHER.heldByHand(entry)).thenReturn(Optional.of(true));

        assertThat(service.withdraw(user, entry.id())).isEqualTo(Result.err(new EntryError.HeldByHand()));
    }

    @Test
    void the_wired_check_runs_one_call_at_a_time() throws Exception {
        var entered = new Semaphore(0);
        var release = new CountDownLatch(1);
        when(PUBLISHER.recordLanded("ckb")).thenAnswer(_ -> {
            entered.release();
            return release.await(10, TimeUnit.SECONDS);
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> check.recordLanded("ckb"));
            assertThat(entered.tryAcquire(5, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> check.recordLanded("ckb"));
            boolean overlapped = entered.tryAcquire(500, TimeUnit.MILLISECONDS);
            release.countDown();

            assertThat(overlapped).isFalse();
            assertThat(first.get()).isTrue();
            assertThat(second.get()).isTrue();
        }
    }
}
