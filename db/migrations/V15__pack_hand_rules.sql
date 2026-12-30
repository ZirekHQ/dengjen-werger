-- Letter rules and sounds that a word file cannot hold, so a maintainer adds them to eDeng by hand (#172).
CREATE TABLE pack_hand_rules (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    language_code TEXT NOT NULL REFERENCES languages(code),
    kind pack_entry_kind NOT NULL,
    key TEXT NOT NULL CHECK (NOT is_blank(key)),
    sounds TEXT[] CHECK (NOT has_blank(sounds) AND array_position(sounds, NULL) IS NULL),
    sound_class sound_class,
    listed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    confirmed_by UUID REFERENCES users(id),
    confirmed_at TIMESTAMPTZ,
    CHECK (CASE kind
        WHEN 'sound' THEN sound_class IS NOT NULL AND sounds IS NULL
        WHEN 'spelling' THEN sounds IS NOT NULL AND cardinality(sounds) > 0 AND sound_class IS NULL
    END),
    CHECK ((confirmed_by IS NULL) = (confirmed_at IS NULL)),
    UNIQUE NULLS NOT DISTINCT (language_code, kind, key, sounds, sound_class)
);

ALTER TABLE pack_hand_rules ENABLE ROW LEVEL SECURITY;
