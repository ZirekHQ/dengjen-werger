-- Volunteer pack entries: the Sounds and Spelling of a language, each reviewed by a second speaker.
CREATE TYPE pack_entry_kind AS ENUM ('sound', 'spelling');
CREATE TYPE sound_class AS ENUM ('vowel', 'consonant');
CREATE TYPE pack_entry_status AS ENUM
  ('pending_review', 'approved', 'one_speaker', 'rejected', 'landed', 'superseded');
CREATE TYPE credit_kind AS ENUM ('named', 'alias', 'none');

ALTER TABLE languages
  ADD COLUMN base_voice TEXT,
  ADD COLUMN created_by UUID REFERENCES users(id);

-- btrim strips spaces only, so blankness is tested as "no non-whitespace character".
CREATE FUNCTION is_blank(value TEXT) RETURNS BOOLEAN AS $$
  SELECT value !~ '\S'
$$ LANGUAGE sql IMMUTABLE STRICT;

-- A CHECK constraint cannot hold a subquery. BEGIN ATOMIC binds is_blank now; a string body resolves it at run time
-- and fails while a dump is restored, because search_path is empty then.
CREATE FUNCTION has_blank(items TEXT[]) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE
BEGIN ATOMIC
  SELECT EXISTS (SELECT 1 FROM unnest(items) AS item WHERE is_blank(item));
END;

CREATE FUNCTION is_superseded(status pack_entry_status) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE STRICT
BEGIN ATOMIC
  SELECT status = 'superseded';
END;

-- `key` is the symbol of a sound and the letters of a spelling.
CREATE TABLE pack_entries (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  language_code TEXT NOT NULL REFERENCES languages(code),
  kind pack_entry_kind NOT NULL,
  key TEXT NOT NULL,
  sound_class sound_class,
  example_word TEXT,
  sounds TEXT[],
  example_written TEXT,
  example_said TEXT[],
  note TEXT,
  submitter_id UUID NOT NULL REFERENCES users(id),
  status pack_entry_status NOT NULL DEFAULT 'pending_review',
  -- One maintainer confirmed the entry alone. A landed entry has no 'one_speaker' status, and a verdict clears this.
  one_speaker BOOLEAN NOT NULL DEFAULT FALSE,
  -- That maintainer, who must not be the one to settle the mark.
  overridden_by UUID REFERENCES users(id),
  -- The entry is in the pack. A rejection that reopens it does not take it out.
  landed BOOLEAN NOT NULL DEFAULT FALSE,
  -- What a superseded entry gets back when the row standing in for it is rejected or withdrawn.
  superseded_from pack_entry_status,
  -- The landed entry this row stands in for.
  replaces_landed UUID REFERENCES pack_entries(id),
  -- The entry this row was saved to replace. Settling follows these links through every change of an entry.
  supersedes UUID REFERENCES pack_entries(id),
  -- A rejection that reopens a marked entry starts a new round.
  review_round INTEGER NOT NULL DEFAULT 1,
  submitted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT pack_entries_key_not_blank CHECK (NOT is_blank(key)),
  CONSTRAINT pack_entries_no_blank_sound CHECK (NOT has_blank(sounds)),
  CONSTRAINT pack_entries_one_speaker_status CHECK (status <> 'one_speaker' OR one_speaker),
  CONSTRAINT pack_entries_mark_names_overrider CHECK (one_speaker = (overridden_by IS NOT NULL)),
  CONSTRAINT pack_entries_landed_status CHECK (status <> 'landed' OR landed),
  CONSTRAINT pack_entries_superseded_from CHECK (
    CASE
      WHEN NOT is_superseded(status) THEN superseded_from IS NULL
      -- An entry in the pack must be restorable.
      ELSE superseded_from IS DISTINCT FROM status AND (superseded_from IS NOT NULL OR NOT landed)
    END),
  -- A NULL element would be stored, then fail when the row is read into an immutable list.
  CONSTRAINT pack_entries_no_null_sound CHECK (array_position(sounds, NULL) IS NULL),
  CONSTRAINT pack_entries_no_null_example_said CHECK (array_position(example_said, NULL) IS NULL),
  CONSTRAINT pack_entries_payload_matches_kind CHECK (
    CASE kind
      WHEN 'sound' THEN num_nonnulls(sound_class, example_word) = 2
        AND num_nulls(sounds, example_written, example_said) = 3
      WHEN 'spelling' THEN num_nonnulls(sounds, example_written, example_said) = 3
        AND num_nulls(sound_class, example_word) = 2
        AND cardinality(sounds) > 0
    END)
);

CREATE UNIQUE INDEX pack_entries_live_key ON pack_entries (language_code, kind, key)
  WHERE status <> 'rejected' AND NOT is_superseded(status);

CREATE TABLE pack_entry_reviews (
  entry_id UUID NOT NULL REFERENCES pack_entries(id),
  reviewer_id UUID NOT NULL REFERENCES users(id),
  verdict review_verdict NOT NULL,
  comment TEXT,
  reviewed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  review_round INTEGER NOT NULL DEFAULT 1,
  -- One verdict settles a round, and nobody reviews an entry twice.
  PRIMARY KEY (entry_id, review_round),
  UNIQUE (entry_id, reviewer_id)
);

CREATE FUNCTION check_entry_reviewer_not_submitter() RETURNS TRIGGER AS $$
BEGIN
  -- Reviews and updates of one entry wait for each other here. The foreign key's KEY SHARE lock lets a submitter_id
  -- change commit beside a review. FOR SHARE lets two reviews hold the entry, then deadlock on its status update.
  IF NEW.reviewer_id = (SELECT submitter_id FROM pack_entries WHERE id = NEW.entry_id FOR NO KEY UPDATE) THEN
    RAISE EXCEPTION 'reviewer cannot review their own pack entry';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER pack_entry_reviews_reviewer_not_submitter
  BEFORE INSERT OR UPDATE OF reviewer_id, entry_id ON pack_entry_reviews
  FOR EACH ROW EXECUTE FUNCTION check_entry_reviewer_not_submitter();

CREATE FUNCTION check_entry_submitter_not_reviewer() RETURNS TRIGGER AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM pack_entry_reviews WHERE entry_id = NEW.id AND reviewer_id = NEW.submitter_id) THEN
    RAISE EXCEPTION 'reviewer cannot review their own pack entry';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER pack_entries_submitter_not_reviewer
  BEFORE UPDATE OF submitter_id ON pack_entries
  FOR EACH ROW EXECUTE FUNCTION check_entry_submitter_not_reviewer();

CREATE TABLE language_speakers (
  language_code TEXT NOT NULL REFERENCES languages(code),
  user_id UUID NOT NULL REFERENCES users(id),
  PRIMARY KEY (language_code, user_id)
);

CREATE TABLE language_invites (
  token TEXT PRIMARY KEY,
  language_code TEXT NOT NULL REFERENCES languages(code),
  inviter_id UUID NOT NULL REFERENCES users(id),
  expires_at TIMESTAMPTZ NOT NULL,
  accepted_by UUID REFERENCES users(id)
);

CREATE TABLE volunteer_terms (
  user_id UUID PRIMARY KEY REFERENCES users(id),
  accepted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  sources TEXT NOT NULL,
  credit_kind credit_kind NOT NULL,
  credit_text TEXT,
  CONSTRAINT volunteer_terms_credit_text_unless_none CHECK ((credit_kind = 'none') = (credit_text IS NULL)),
  CONSTRAINT volunteer_terms_credit_text_not_blank CHECK (NOT is_blank(credit_text))
);
