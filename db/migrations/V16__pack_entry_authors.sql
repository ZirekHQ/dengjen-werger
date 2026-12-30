-- A maintainer's edit leaves the volunteer an author of the new entry, so no author may review it.
-- BEGIN ATOMIC binds the table now; a string body would resolve it through the caller's search_path.
CREATE FUNCTION pack_entry_authors(entry UUID) RETURNS SETOF UUID LANGUAGE sql STABLE
BEGIN ATOMIC
  WITH RECURSIVE replaced AS (
    SELECT id, submitter_id, supersedes FROM pack_entries WHERE id = entry
    UNION
    SELECT e.id, e.submitter_id, e.supersedes FROM pack_entries e JOIN replaced r ON e.id = r.supersedes
  )
  SELECT submitter_id FROM replaced;
END;

-- The triggers repeat the walk: V13 lets only the owner execute a function, and a role that row level security
-- stops must be refused by that, not by the function.
CREATE OR REPLACE FUNCTION check_entry_reviewer_not_submitter() RETURNS TRIGGER AS $$
BEGIN
  -- Reviews and updates of one entry wait for each other here. The foreign key's KEY SHARE lock lets a submitter_id
  -- change commit beside a review. FOR SHARE lets two reviews hold the entry, then deadlock on its status update.
  PERFORM 1 FROM pack_entries WHERE id = NEW.entry_id FOR NO KEY UPDATE;
  IF EXISTS (
    WITH RECURSIVE replaced AS (
      SELECT id, submitter_id, supersedes FROM pack_entries WHERE id = NEW.entry_id
      UNION
      SELECT e.id, e.submitter_id, e.supersedes FROM pack_entries e JOIN replaced r ON e.id = r.supersedes
    )
    SELECT 1 FROM replaced WHERE submitter_id = NEW.reviewer_id
  ) THEN
    RAISE EXCEPTION 'reviewer cannot review their own pack entry';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- A change of one entry also changes the authors of every entry that replaced it.
CREATE OR REPLACE FUNCTION check_entry_submitter_not_reviewer() RETURNS TRIGGER AS $$
BEGIN
  IF EXISTS (
    WITH RECURSIVE replacing AS (
      SELECT NEW.id AS id
      UNION
      SELECT e.id FROM pack_entries e JOIN replacing r ON e.supersedes = r.id
    ), authored AS (
      SELECT e.id AS entry_id, e.submitter_id, e.supersedes FROM pack_entries e JOIN replacing r ON e.id = r.id
      UNION
      SELECT a.entry_id, e.submitter_id, e.supersedes FROM pack_entries e JOIN authored a ON e.id = a.supersedes
    )
    SELECT 1 FROM pack_entry_reviews v JOIN authored a ON v.entry_id = a.entry_id AND v.reviewer_id = a.submitter_id
  ) THEN
    RAISE EXCEPTION 'reviewer cannot review their own pack entry';
  END IF;
  RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- AFTER, so that the authors are read with the new values.
DROP TRIGGER pack_entries_submitter_not_reviewer ON pack_entries;
CREATE TRIGGER pack_entries_submitter_not_reviewer
  AFTER UPDATE OF submitter_id, supersedes ON pack_entries
  FOR EACH ROW EXECUTE FUNCTION check_entry_submitter_not_reviewer();
