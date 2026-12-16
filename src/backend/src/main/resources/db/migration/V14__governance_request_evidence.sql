-- A new discharge request starts a new approval cycle. Do not invent an order for legacy rows.
ALTER TABLE medora.discharge_request ADD COLUMN request_sequence BIGINT;
ALTER TABLE medora.discharge_request ADD CONSTRAINT ck_discharge_request_sequence
    CHECK (request_sequence IS NULL OR request_sequence > 0);
CREATE UNIQUE INDEX ux_discharge_request_sequence
    ON medora.discharge_request(facility_id,encounter_id,request_sequence);

CREATE VIEW medora.current_discharge_request AS
SELECT request.id,request.facility_id,request.encounter_id
FROM medora.discharge_request request
WHERE (request.request_sequence IS NOT NULL AND NOT EXISTS (
    SELECT 1 FROM medora.discharge_request newer
    WHERE newer.facility_id=request.facility_id AND newer.encounter_id=request.encounter_id
        AND newer.request_sequence > request.request_sequence
)) OR (request.request_sequence IS NULL AND NOT EXISTS (
    SELECT 1 FROM medora.discharge_request other
    WHERE other.facility_id=request.facility_id AND other.encounter_id=request.encounter_id
        AND other.id<>request.id
));

-- Currentness is checked by the service under the shared facility lock; this guard is row-local.
CREATE FUNCTION medora.protect_governance_request() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    decision_field TEXT;
    decision_reason TEXT;
BEGIN
    IF TG_OP IN ('DELETE','TRUNCATE') THEN
        RAISE EXCEPTION 'Governance request evidence is immutable';
    END IF;
    decision_field := CASE WHEN TG_TABLE_NAME='merge_request' THEN 'verification_reason' ELSE 'decision_reason' END;
    decision_reason := to_jsonb(NEW)->>decision_field;
    IF TG_OP='INSERT' THEN
        IF NEW.status<>'PENDING' OR NEW.version<>0 OR NEW.resolved_by IS NOT NULL
            OR NEW.resolved_at IS NOT NULL OR decision_reason IS NOT NULL THEN
            RAISE EXCEPTION 'Governance requests must start pending';
        END IF;
        IF TG_TABLE_NAME='discharge_request' THEN
            IF NEW.request_sequence IS NULL OR NEW.request_sequence<=0 THEN
                RAISE EXCEPTION 'New discharge requests require an ordered sequence';
            END IF;
        END IF;
        RETURN NEW;
    END IF;
    IF OLD.status<>'PENDING' OR NEW.status='PENDING'
        OR (to_jsonb(NEW)-ARRAY['status','version','resolved_by','resolved_at',decision_field])
            IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['status','version','resolved_by','resolved_at',decision_field]) THEN
        RAISE EXCEPTION 'Governance request evidence is immutable';
    END IF;
    IF NEW.version IS DISTINCT FROM OLD.version+1 OR NEW.resolved_by IS NULL
        OR NEW.resolved_at IS NULL OR decision_reason IS NULL OR btrim(decision_reason)='' THEN
        RAISE EXCEPTION 'A governance decision requires version, resolver, time and reason';
    END IF;
    IF TG_TABLE_NAME='merge_request' THEN
        IF NEW.status NOT IN ('COMPLETED','REJECTED') THEN
            RAISE EXCEPTION 'Invalid merge decision';
        END IF;
    ELSE
        IF NEW.status NOT IN ('APPROVED','REJECTED') OR NEW.resolved_by=OLD.requested_by THEN
            RAISE EXCEPTION 'Discharge decisions require a different authorized person';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merge_request_evidence BEFORE INSERT OR UPDATE OR DELETE ON medora.merge_request
FOR EACH ROW EXECUTE FUNCTION medora.protect_governance_request();
CREATE TRIGGER discharge_request_evidence BEFORE INSERT OR UPDATE OR DELETE ON medora.discharge_request
FOR EACH ROW EXECUTE FUNCTION medora.protect_governance_request();
CREATE TRIGGER merge_request_no_truncate BEFORE TRUNCATE ON medora.merge_request
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_governance_request();
CREATE TRIGGER discharge_request_no_truncate BEFORE TRUNCATE ON medora.discharge_request
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_governance_request();
