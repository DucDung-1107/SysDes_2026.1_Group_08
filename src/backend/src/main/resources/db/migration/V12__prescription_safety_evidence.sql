-- The existing immutable-row trigger also protects this new evidence after issue/cancel.
ALTER TABLE medora.prescription ADD COLUMN safety_evidence JSONB;

-- V5 used generated names. Resolve only the exact legacy constraints; never drop unrelated guards.
DO $$
DECLARE
    issue_check TEXT;
    successor_unique TEXT;
BEGIN
    SELECT conname INTO STRICT issue_check FROM pg_constraint
    WHERE conrelid='medora.prescription'::regclass AND contype='c'
      AND pg_get_expr(conbin,conrelid) LIKE '%issued_at IS NOT NULL%'
      AND pg_get_expr(conbin,conrelid) LIKE '%issued_by IS NOT NULL%';
    SELECT conname INTO STRICT successor_unique FROM pg_constraint
    WHERE conrelid='medora.prescription'::regclass AND contype='u'
      AND conkey=ARRAY[(SELECT attnum FROM pg_attribute
          WHERE attrelid='medora.prescription'::regclass AND attname='predecessor_id')]::smallint[];
    EXECUTE format('ALTER TABLE medora.prescription DROP CONSTRAINT %I',issue_check);
    EXECUTE format('ALTER TABLE medora.prescription DROP CONSTRAINT %I',successor_unique);
END; $$;

ALTER TABLE medora.prescription ADD CONSTRAINT prescription_issue_or_cancel_evidence CHECK (
    (status='DRAFT' AND canceled_at IS NULL AND canceled_by IS NULL AND cancel_reason IS NULL)
    OR (status IN ('ISSUED','SUPERSEDED') AND issued_at IS NOT NULL AND issued_by IS NOT NULL
        AND canceled_at IS NULL AND canceled_by IS NULL AND cancel_reason IS NULL)
    OR (status='CANCELED' AND canceled_at IS NOT NULL AND canceled_by IS NOT NULL
        AND nullif(btrim(cancel_reason),'') IS NOT NULL)
);

-- A canceled draft stays in history without preventing a replacement amendment.
CREATE UNIQUE INDEX prescription_live_successor ON medora.prescription(predecessor_id)
WHERE predecessor_id IS NOT NULL AND status<>'CANCELED';

-- Keep V11 prescription_display unchanged: JSONB is read explicitly only for safety evidence.
-- PostgreSQL expanded V11's star at creation. A future view recreation must explicitly
-- exclude safety_evidence; the ordinary search/export/dedup DTO must never expose it.
