-- Reject stale catalog edits without changing historical encounter diagnoses.
ALTER TABLE medora.diagnosis_catalog
    ADD COLUMN version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0);
