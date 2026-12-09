-- A terminal result may receive its first clinical review. Once recorded, the
-- reviewer and review timestamp form evidence and cannot be rewritten.
CREATE OR REPLACE FUNCTION medora.protect_procedure_result() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status IN ('COMPLETED','CANCELED','NOT_PERFORMED') AND
        (TG_OP='DELETE' OR (to_jsonb(NEW)-ARRAY['reviewed_by','reviewed_at','version'])
            IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['reviewed_by','reviewed_at','version'])) THEN
        RAISE EXCEPTION 'Terminal procedure evidence is immutable';
    END IF;
    IF OLD.reviewed_at IS NOT NULL AND
        (TG_OP='DELETE' OR NEW.reviewed_at IS DISTINCT FROM OLD.reviewed_at
            OR NEW.reviewed_by IS DISTINCT FROM OLD.reviewed_by) THEN
        RAISE EXCEPTION 'Recorded procedure review is immutable';
    END IF;
    RETURN CASE WHEN TG_OP='DELETE' THEN OLD ELSE NEW END;
END; $$;
