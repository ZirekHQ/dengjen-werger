-- Only Werger reads or writes these tables (#178). Row level security with no policy gives every other role nothing,
-- whatever its grants. It is not forced, so the tables' owner, which Werger must connect as, is not subject to it.
ALTER TABLE account_deletions ENABLE ROW LEVEL SECURITY;
ALTER TABLE language_invites ENABLE ROW LEVEL SECURITY;
ALTER TABLE language_speakers ENABLE ROW LEVEL SECURITY;
ALTER TABLE languages ENABLE ROW LEVEL SECURITY;
ALTER TABLE pack_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE pack_entry_reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE points_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE pronunciation_fix_reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE pronunciation_fixes ENABLE ROW LEVEL SECURITY;
ALTER TABLE reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE streak_state ENABLE ROW LEVEL SECURITY;
ALTER TABLE submissions ENABLE ROW LEVEL SECURITY;
ALTER TABLE tm_segments ENABLE ROW LEVEL SECURITY;
ALTER TABLE users ENABLE ROW LEVEL SECURITY;
ALTER TABLE volunteer_terms ENABLE ROW LEVEL SECURITY;
ALTER TABLE work_items ENABLE ROW LEVEL SECURITY;

-- Every role may execute a new function through PUBLIC, so revoking from the Data API roles alone changes nothing.
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC;

-- Supabase grants its Data API roles access to schema public by default; a plain Postgres does not have the roles.
-- The default privileges cover only what the role running this file creates later.
DO $$
DECLARE api_role TEXT;
BEGIN
  FOR api_role IN SELECT rolname FROM pg_roles WHERE rolname IN ('anon', 'authenticated') LOOP
    EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM %I', api_role);
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', api_role);
    EXECUTE format('REVOKE ALL ON ALL FUNCTIONS IN SCHEMA public FROM %I', api_role);
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM %I', api_role);
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM %I', api_role);
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON FUNCTIONS FROM %I', api_role);
  END LOOP;
END $$;
