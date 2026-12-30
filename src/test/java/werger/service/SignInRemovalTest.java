package werger.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import werger.adapters.db.SignInRemovalRepo;
import werger.ports.Result;
import werger.ports.SignInRecordError;
import werger.ports.SignInRecords;

class SignInRemovalTest {
    private static final Result<SignInRecordError, Void> DOWN =
            Result.err(new SignInRecordError.Unavailable("status 500"));
    private static final Result<SignInRecordError, Void> REFUSED = Result.err(new SignInRecordError.Refused(401));
    private static final Result<SignInRecordError, Void> GONE = Result.ok(null);

    private static final String SUBJECT = "6f1d2c9a-4b7e-4f0a-9c3d-2e8a5b1f7d40";

    private static class Pending extends SignInRemovalRepo {
        private final List<String> subjects = new ArrayList<>(List.of("a"));
        private boolean unreadable;
        private boolean unwritable;

        Pending() {
            super(new JdbcTemplate());
        }

        @Override
        public List<String> subjects() {
            if (unreadable) {
                throw new QueryTimeoutException("the rows cannot be read");
            }
            return List.copyOf(subjects);
        }

        @Override
        public void remove(String subject) {
            if (unwritable) {
                throw new QueryTimeoutException("the row of " + subject + " cannot be removed");
            }
            subjects.remove(subject);
        }
    }

    private final Pending pending = new Pending();
    private final Deque<Result<SignInRecordError, Void>> answers = new ArrayDeque<>();
    private boolean providerThrows;
    private final SignInRecords records = subject -> {
        if (providerThrows) {
            throw new IllegalStateException("the provider client failed for " + subject);
        }
        return answers.pop();
    };
    private final List<Duration> delays = new ArrayList<>();
    private final Deque<Runnable> waiting = new ArrayDeque<>();
    private final SignInRemoval removal = new SignInRemoval(records, pending, (delay, task) -> {
        delays.add(delay);
        waiting.add(task);
    });

    @Test
    void aRemovedRecordLeavesNothingWaiting() {
        answers.add(GONE);

        assertThat(removal.remove("a")).isTrue();
        assertThat(pending.subjects()).isEmpty();
        assertThat(waiting).isEmpty();
    }

    @Test
    void aFailureKeepsTheRowAndRetriesWithGrowingDelays() {
        answers.addAll(List.of(DOWN, REFUSED, GONE));

        assertThat(removal.remove("a")).isFalse();
        assertThat(pending.subjects()).containsExactly("a");
        waiting.pop().run();
        waiting.pop().run();

        assertThat(delays).containsExactly(Duration.ofSeconds(30), Duration.ofMinutes(1));
        assertThat(pending.subjects()).isEmpty();
        assertThat(waiting).isEmpty();
    }

    @Test
    void oneRetryWaitsForASubjectHoweverOftenItFails() {
        answers.addAll(List.of(DOWN, DOWN));

        removal.remove("a");
        removal.remove("a");

        assertThat(waiting).hasSize(1);
    }

    @Test
    void theRowsLeftByAnEarlierRunAreTried() throws InterruptedException {
        answers.add(GONE);

        removal.catchUp().join();

        assertThat(pending.subjects()).isEmpty();
    }

    @Test
    void rowsThatCannotBeReadAtStartAreReadAgain() throws InterruptedException {
        pending.unreadable = true;
        answers.add(GONE);

        removal.catchUp().join();
        pending.unreadable = false;
        waiting.pop().run();

        assertThat(delays).containsExactly(Duration.ofSeconds(30));
        assertThat(pending.subjects()).isEmpty();
    }

    @Test
    void aProviderCallThatThrowsIsTriedAgain() {
        providerThrows = true;

        assertThat(removal.remove("a")).isFalse();
        providerThrows = false;
        answers.add(GONE);
        waiting.pop().run();

        assertThat(pending.subjects()).isEmpty();
        assertThat(waiting).isEmpty();
    }

    @Test
    void aRecordThatIsGoneIsReportedGoneAndItsRowIsCleanedUpLater() {
        pending.unwritable = true;
        answers.addAll(List.of(GONE, GONE));

        assertThat(removal.remove("a")).isTrue();
        assertThat(pending.subjects()).containsExactly("a");
        pending.unwritable = false;
        waiting.pop().run();

        assertThat(pending.subjects()).isEmpty();
        assertThat(waiting).isEmpty();
    }

    @Test
    void aRefusedKeyIsAnErrorAndAnOutageIsAWarning() {
        answers.addAll(List.of(REFUSED, Result.err(new SignInRecordError.Refused(403)), DOWN));

        List<ILoggingEvent> lines = linesLoggedBy(() -> {
            removal.remove(SUBJECT);
            removal.remove(SUBJECT);
            removal.remove(SUBJECT);
        });

        assertThat(lines).extracting(ILoggingEvent::getLevel).containsExactly(Level.ERROR, Level.ERROR, Level.WARN);
        assertThat(lines).allSatisfy(SignInRemovalTest::namesNoSubject);
    }

    @Test
    void neitherAnExceptionNorAFailedRowCleanupPutsTheSubjectInTheLog() {
        pending.unwritable = true;
        answers.add(GONE);

        List<ILoggingEvent> lines = linesLoggedBy(() -> {
            removal.remove(SUBJECT);
            providerThrows = true;
            removal.remove(SUBJECT);
        });

        assertThat(lines).hasSize(2).allSatisfy(SignInRemovalTest::namesNoSubject);
    }

    private static void namesNoSubject(ILoggingEvent line) {
        assertThat(line.getFormattedMessage()).doesNotContain(SUBJECT);
        assertThat(line.getThrowableProxy()).isNull();
    }

    private static List<ILoggingEvent> linesLoggedBy(Runnable action) {
        Logger log = (Logger) LoggerFactory.getLogger(SignInRemoval.class);
        ListAppender<ILoggingEvent> heard = new ListAppender<>();
        heard.start();
        log.addAppender(heard);
        try {
            action.run();
            return heard.list;
        } finally {
            log.detachAppender(heard);
        }
    }

    @Test
    void aClosedServiceSchedulesNothing() {
        answers.add(DOWN);
        removal.close();

        removal.remove("a");

        assertThat(waiting).isEmpty();
    }
}
