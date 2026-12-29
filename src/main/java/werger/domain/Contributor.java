package werger.domain;

import java.util.UUID;

/** Someone who submitted entries: where their knowledge comes from and how to name them. */
public record Contributor(UUID user, String sources, Credit credit) {}
