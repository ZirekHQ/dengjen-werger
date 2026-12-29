package werger.domain;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** A link that makes its first other user a speaker of {@code language}. */
public record Invite(String language, UUID inviter, Instant expiresAt, Optional<UUID> acceptedBy) {}
