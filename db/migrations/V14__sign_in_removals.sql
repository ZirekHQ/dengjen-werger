-- Sign-in records that Werger still has to delete at the sign-in provider (#173). A row has no link to users.
CREATE TABLE sign_in_removals (
    subject TEXT PRIMARY KEY,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
ALTER TABLE sign_in_removals ENABLE ROW LEVEL SECURITY;
