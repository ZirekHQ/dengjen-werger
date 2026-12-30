package werger.domain;

import java.util.UUID;

/** A rule on the list of one language. */
public record ListedHandRule(UUID id, String language, HandRule rule) {}
