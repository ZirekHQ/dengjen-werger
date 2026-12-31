package werger.service;

import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import werger.domain.HandRule;
import werger.ports.SourceError;

/** What the tests of a publishing run that stops early share. */
final class EarlyStops {
    static final SourceError DOWN = new SourceError.Transient("down");
    static final RuntimeException BROKEN = new DataAccessResourceFailureException("broken");

    private EarlyStops() {}

    static void breakDown() {
        throw BROKEN;
    }

    /** A list with one rule that no entry needs, so a run that reaches the list changes it. */
    static StubHandRules seededHandList() {
        StubHandRules rules = new StubHandRules();
        rules.add("zxx", new HandRule.Letters("q", List.of("q")));
        return rules;
    }

    /** The result of the run, or the database failure that ended it. */
    static Object attempt(PackPublisher run) {
        try {
            return run.publish("zxx");
        } catch (DataAccessException e) {
            return e;
        }
    }
}
