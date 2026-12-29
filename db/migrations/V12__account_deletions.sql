-- Refuses a sign-in token from before the subject's account was deleted. The table has no reference to the deleted
-- users row on purpose, and holds only a SHA-256 hash of the sign-in provider's subject.
CREATE TABLE account_deletions (
  subject_hash BYTEA PRIMARY KEY CHECK (octet_length(subject_hash) = 32),
  deleted_at TIMESTAMPTZ NOT NULL
);
