package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import werger.adapters.db.ItFixture;
import werger.adapters.db.PackEntryRepo;
import werger.domain.Contributor;
import werger.domain.Credit;
import werger.domain.PackEntry;
import werger.domain.PackEntryStatus;
import werger.domain.PackRow;
import werger.domain.ReviewState;
import werger.domain.SoundClass;
import werger.ports.PackTarget;
import werger.ports.Result;
import werger.ports.SourceError;

class PackPublisherIT {
    private static final URI PULL = URI.create("https://github.com/ZirekHQ/eDeng/pull/3");

    private static final class StubTarget implements PackTarget {
        Optional<String> content = Optional.empty();
        final List<String> proposed = new ArrayList<>();
        Runnable meanwhile = () -> {};

        @Override
        public Result<SourceError, Snapshot> current(String language) {
            return Result.ok(new Snapshot(content, "main-sha", "drafts/" + language + "/language.toml"));
        }

        @Override
        public Result<SourceError, URI> propose(String language, Snapshot base, String file, String description) {
            proposed.add(file);
            return Result.ok(PULL);
        }
    }

    private final StubTarget target = new StubTarget();
    private ItFixture fixture;
    private PackEntryRepo entries;
    private PackPublisher publisher;
    private UUID submitter;
    private String language;

    @BeforeEach
    void open() {
        fixture = ItFixture.open("packpublisher");
        entries = new PackEntryRepo(fixture.jdbc());
        publisher = new PackPublisher(entries, target, fixture.transactions());
        submitter = fixture.newUser();
        language = newCode();
    }

    @AfterEach
    void close() {
        fixture.close();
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

    private PackEntry vowel(String symbol) {
        PackEntry entry = new PackEntry.Sound(
                UUID.randomUUID(),
                language,
                submitter,
                Instant.now(),
                Optional.empty(),
                symbol,
                SoundClass.VOWEL,
                "word");
        assertThat(entries.insertIfFree(entry)).isTrue();
        return entry;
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

    private boolean settle(PackRow row) {
        return Boolean.TRUE.equals(fixture.transactions().execute(status -> entries.settle(row)));
    }

    @Test
    void an_entry_lands_once_the_file_holds_it() {
        PackEntry a = approvedVowel("a");

        assertThat(publisher.publish(language))
                .isEqualTo(Result.ok(new PackPublication.Proposed(PULL, List.of(a.id()))));
        assertThat(state(a).landed()).isFalse();

        target.content = Optional.of(target.proposed.getFirst());

        assertThat(publisher.publish(language)).isEqualTo(Result.ok(new PackPublication.UpToDate()));
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.LANDED);
        assertThat(state(a).landed()).isTrue();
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
    void a_reopened_row_lands_and_keeps_waiting() {
        PackEntry a = approvedVowel("a");
        ReviewState from = state(a);
        assertThat(entries.move(a.id(), from, from.reopened())).isTrue();

        assertThat(settle(row(a))).isTrue();
        assertThat(state(a).status()).isEqualTo(PackEntryStatus.PENDING_REVIEW);
        assertThat(state(a).landed()).isTrue();
    }

    @Test
    void settling_a_stand_in_takes_the_old_entry_out_of_the_pack() {
        PackEntry old = approvedVowel("a");
        assertThat(settle(row(old))).isTrue();
        assertThat(entries.supersede(old.id())).isTrue();
        PackEntry standIn = approvedVowel("e");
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
        entries.standFor(standIn.id(), old.id());

        fixture.transactions().executeWithoutResult(status -> {
            entries.settle(row(standIn));
            status.setRollbackOnly();
        });

        assertThat(state(standIn).landed()).isFalse();
        assertThat(state(old).landed()).isTrue();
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
