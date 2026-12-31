-- The entry that has the line a confirmed one also needs, as the last publishing run saw it (#181).
ALTER TABLE pack_entries ADD COLUMN left_out_for UUID REFERENCES pack_entries(id) ON DELETE SET NULL;
