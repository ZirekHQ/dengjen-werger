package werger;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;

/** The log levels of the JVM as they were at {@link #saved}. Closing sets them again. */
final class LogLevels implements AutoCloseable {
    private final Map<String, Level> levels;

    private LogLevels(Map<String, Level> levels) {
        this.levels = levels;
    }

    static LogLevels saved() {
        return new LogLevels(context().getLoggerList().stream()
                .filter(logger -> logger.getLevel() != null)
                .collect(Collectors.toUnmodifiableMap(Logger::getName, Logger::getLevel)));
    }

    // A logger without a saved level gets none, so it inherits again.
    @Override
    public void close() {
        context().getLoggerList().forEach(logger -> logger.setLevel(levels.get(logger.getName())));
    }

    private static LoggerContext context() {
        return (LoggerContext) LoggerFactory.getILoggerFactory();
    }
}
