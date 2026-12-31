-- When a run found a listed sound in eDeng's inventory with no maintainer's confirmation (#182).
ALTER TABLE pack_hand_rules ADD COLUMN found_at TIMESTAMPTZ;
