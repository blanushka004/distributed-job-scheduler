ALTER TABLE runs ADD COLUMN rerun_of bigint REFERENCES runs(id);
