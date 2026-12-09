-- Internal operational labels, never statutory invoice/receipt numbers or authorization tokens.
-- Run before serving traffic and stop other writers. A lock timeout rolls the migration back.
-- V1-V10 and their immutable root/evidence guards remain untouched.
SET LOCAL lock_timeout = '10s';
LOCK TABLE medora.encounter, medora.prescription, medora.procedure_order, medora.invoice, medora.payment, medora.refund IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE medora.business_code_counter DROP CONSTRAINT business_code_counter_kind_check;
ALTER TABLE medora.business_code_counter ADD CONSTRAINT business_code_counter_kind_check
    CHECK (kind IN ('PATIENT','APPOINTMENT','ENCOUNTER','PRESCRIPTION','PROCEDURE','INVOICE','PAYMENT','REFUND'));

CREATE FUNCTION medora.allocate_business_code(p_kind text, p_facility uuid, p_created timestamptz)
RETURNS varchar LANGUAGE plpgsql SET search_path = pg_catalog, medora AS $$
DECLARE
    v_prefix text;
    v_clinic text;
    v_year integer;
    v_sequence bigint;
BEGIN
    IF p_created IS NULL THEN RAISE EXCEPTION 'Reference creation time is required'; END IF;
    v_prefix := CASE p_kind WHEN 'PATIENT' THEN 'BN' WHEN 'APPOINTMENT' THEN 'LH'
        WHEN 'ENCOUNTER' THEN 'LK'
        WHEN 'PRESCRIPTION' THEN 'DT'
        WHEN 'PROCEDURE' THEN 'CD'
        WHEN 'INVOICE' THEN 'HD'
        WHEN 'PAYMENT' THEN 'TT'
        WHEN 'REFUND' THEN 'HT'
        ELSE NULL END;
    IF v_prefix IS NULL THEN RAISE EXCEPTION 'Unsupported reference kind'; END IF;
    -- Match the V9 calendar rule and minimum-six-digit format, including historical rows.
    v_year := extract(year FROM p_created AT TIME ZONE 'Asia/Ho_Chi_Minh')::integer;
    -- Compatible with FK KEY SHARE locks; serialize all kinds before taking counter locks.
    SELECT code INTO STRICT v_clinic FROM medora.facility WHERE id=p_facility FOR NO KEY UPDATE;
    INSERT INTO medora.business_code_counter(kind,facility_id,code_year,last_value)
        VALUES(p_kind,p_facility,v_year,1)
        ON CONFLICT(kind,facility_id,code_year) DO UPDATE
        SET last_value=medora.business_code_counter.last_value+1
        RETURNING last_value INTO v_sequence;
    RETURN v_prefix || '-' || v_clinic || '-' || v_year || '-' ||
        lpad(v_sequence::text,greatest(6,length(v_sequence::text)),'0');
END;
$$;

-- Five roots already have the composite candidate key. Refund needs an additive key.
ALTER TABLE medora.refund ADD CONSTRAINT uq_refund_id_facility UNIQUE(id,facility_id);

CREATE TABLE medora.encounter_reference (
    encounter_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(encounter_id,facility_id) REFERENCES medora.encounter(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE TABLE medora.prescription_reference (
    prescription_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(prescription_id,facility_id) REFERENCES medora.prescription(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE TABLE medora.procedure_order_reference (
    order_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(order_id,facility_id) REFERENCES medora.procedure_order(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE TABLE medora.invoice_reference (
    invoice_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(invoice_id,facility_id) REFERENCES medora.invoice(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE TABLE medora.payment_reference (
    payment_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(payment_id,facility_id) REFERENCES medora.payment(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE TABLE medora.refund_reference (
    refund_id uuid PRIMARY KEY,
    facility_id uuid NOT NULL REFERENCES medora.facility(id),
    code varchar(80) NOT NULL,
    FOREIGN KEY(refund_id,facility_id) REFERENCES medora.refund(id,facility_id) ON DELETE NO ACTION,
    UNIQUE(facility_id,code)
);

CREATE FUNCTION medora.protect_business_reference() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, medora AS $$
BEGIN
    RAISE EXCEPTION 'Business references are immutable';
END;
$$;

CREATE TRIGGER encounter_reference_immutable BEFORE UPDATE OR DELETE ON medora.encounter_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER encounter_reference_no_truncate BEFORE TRUNCATE ON medora.encounter_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

CREATE TRIGGER prescription_reference_immutable BEFORE UPDATE OR DELETE ON medora.prescription_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER prescription_reference_no_truncate BEFORE TRUNCATE ON medora.prescription_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

CREATE TRIGGER procedure_order_reference_immutable BEFORE UPDATE OR DELETE ON medora.procedure_order_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER procedure_order_reference_no_truncate BEFORE TRUNCATE ON medora.procedure_order_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

CREATE TRIGGER invoice_reference_immutable BEFORE UPDATE OR DELETE ON medora.invoice_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER invoice_reference_no_truncate BEFORE TRUNCATE ON medora.invoice_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

CREATE TRIGGER payment_reference_immutable BEFORE UPDATE OR DELETE ON medora.payment_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER payment_reference_no_truncate BEFORE TRUNCATE ON medora.payment_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

CREATE TRIGGER refund_reference_immutable BEFORE UPDATE OR DELETE ON medora.refund_reference
FOR EACH ROW EXECUTE FUNCTION medora.protect_business_reference();
CREATE TRIGGER refund_reference_no_truncate BEFORE TRUNCATE ON medora.refund_reference
FOR EACH STATEMENT EXECUTE FUNCTION medora.protect_business_reference();

-- An explicit ordered loop makes backfill order independent of expression evaluation order.
-- Inserts are idempotent by root identity. The whole migration/counters commit atomically.
DO $$
DECLARE r record;
BEGIN
    FOR r IN SELECT e.id,e.facility_id,e.created_at AS created FROM medora.encounter e
        WHERE NOT EXISTS(SELECT 1 FROM medora.encounter_reference n WHERE n.encounter_id=e.id)
        ORDER BY e.facility_id,e.created_at,e.id
    LOOP
        INSERT INTO medora.encounter_reference(encounter_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('ENCOUNTER',r.facility_id,r.created));
    END LOOP;
    FOR r IN SELECT e.id,e.facility_id,e.created_at AS created FROM medora.prescription e
        WHERE NOT EXISTS(SELECT 1 FROM medora.prescription_reference n WHERE n.prescription_id=e.id)
        ORDER BY e.facility_id,e.created_at,e.id
    LOOP
        INSERT INTO medora.prescription_reference(prescription_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('PRESCRIPTION',r.facility_id,r.created));
    END LOOP;
    FOR r IN SELECT e.id,e.facility_id,e.created_at AS created FROM medora.procedure_order e
        WHERE NOT EXISTS(SELECT 1 FROM medora.procedure_order_reference n WHERE n.order_id=e.id)
        ORDER BY e.facility_id,e.created_at,e.id
    LOOP
        INSERT INTO medora.procedure_order_reference(order_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('PROCEDURE',r.facility_id,r.created));
    END LOOP;
    FOR r IN SELECT e.id,e.facility_id,e.created_at AS created FROM medora.invoice e
        WHERE NOT EXISTS(SELECT 1 FROM medora.invoice_reference n WHERE n.invoice_id=e.id)
        ORDER BY e.facility_id,e.created_at,e.id
    LOOP
        INSERT INTO medora.invoice_reference(invoice_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('INVOICE',r.facility_id,r.created));
    END LOOP;
    FOR r IN SELECT e.id,e.facility_id,e.recorded_at AS created FROM medora.payment e
        WHERE NOT EXISTS(SELECT 1 FROM medora.payment_reference n WHERE n.payment_id=e.id)
        ORDER BY e.facility_id,e.recorded_at,e.id
    LOOP
        INSERT INTO medora.payment_reference(payment_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('PAYMENT',r.facility_id,r.created));
    END LOOP;
    FOR r IN SELECT e.id,e.facility_id,e.requested_at AS created FROM medora.refund e
        WHERE NOT EXISTS(SELECT 1 FROM medora.refund_reference n WHERE n.refund_id=e.id)
        ORDER BY e.facility_id,e.requested_at,e.id
    LOOP
        INSERT INTO medora.refund_reference(refund_id,facility_id,code)
        VALUES(r.id,r.facility_id,medora.allocate_business_code('REFUND',r.facility_id,r.created));
    END LOOP;
END;
$$;

CREATE FUNCTION medora.assign_business_reference() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, medora AS $$
BEGIN
    IF TG_TABLE_SCHEMA <> 'medora' THEN RAISE EXCEPTION 'Unsupported reference schema'; END IF;
    IF TG_TABLE_NAME='encounter' THEN
        INSERT INTO medora.encounter_reference(encounter_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('ENCOUNTER',NEW.facility_id,NEW.created_at));
    ELSIF TG_TABLE_NAME='prescription' THEN
        INSERT INTO medora.prescription_reference(prescription_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('PRESCRIPTION',NEW.facility_id,NEW.created_at));
    ELSIF TG_TABLE_NAME='procedure_order' THEN
        INSERT INTO medora.procedure_order_reference(order_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('PROCEDURE',NEW.facility_id,NEW.created_at));
    ELSIF TG_TABLE_NAME='invoice' THEN
        INSERT INTO medora.invoice_reference(invoice_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('INVOICE',NEW.facility_id,NEW.created_at));
    ELSIF TG_TABLE_NAME='payment' THEN
        INSERT INTO medora.payment_reference(payment_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('PAYMENT',NEW.facility_id,NEW.recorded_at));
    ELSIF TG_TABLE_NAME='refund' THEN
        INSERT INTO medora.refund_reference(refund_id,facility_id,code)
        VALUES(NEW.id,NEW.facility_id,medora.allocate_business_code('REFUND',NEW.facility_id,NEW.requested_at));
    ELSE RAISE EXCEPTION 'Unsupported reference table';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER encounter_business_reference AFTER INSERT ON medora.encounter
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.encounter_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.encounter e
JOIN medora.encounter_reference r ON r.encounter_id=e.id AND r.facility_id=e.facility_id;

CREATE TRIGGER prescription_business_reference AFTER INSERT ON medora.prescription
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.prescription_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.prescription e
JOIN medora.prescription_reference r ON r.prescription_id=e.id AND r.facility_id=e.facility_id;

CREATE TRIGGER procedure_order_business_reference AFTER INSERT ON medora.procedure_order
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.procedure_order_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.procedure_order e
JOIN medora.procedure_order_reference r ON r.order_id=e.id AND r.facility_id=e.facility_id;

CREATE TRIGGER invoice_business_reference AFTER INSERT ON medora.invoice
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.invoice_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.invoice e
JOIN medora.invoice_reference r ON r.invoice_id=e.id AND r.facility_id=e.facility_id;

CREATE TRIGGER payment_business_reference AFTER INSERT ON medora.payment
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.payment_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.payment e
JOIN medora.payment_reference r ON r.payment_id=e.id AND r.facility_id=e.facility_id;

CREATE TRIGGER refund_business_reference AFTER INSERT ON medora.refund
FOR EACH ROW EXECUTE FUNCTION medora.assign_business_reference();

-- Display-only: recreate this view in any future migration that changes root columns.
-- Locking/mutation-path reads continue to use the base table.
CREATE VIEW medora.refund_display WITH (security_invoker=true) AS
SELECT e.*,r.code FROM medora.refund e
JOIN medora.refund_reference r ON r.refund_id=e.id AND r.facility_id=e.facility_id;

CREATE FUNCTION medora.protect_legacy_business_code() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, medora AS $$
BEGIN
    IF OLD.code IS DISTINCT FROM NEW.code THEN RAISE EXCEPTION 'Business references are immutable'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER patient_business_code_immutable BEFORE UPDATE OF code ON medora.patient
FOR EACH ROW EXECUTE FUNCTION medora.protect_legacy_business_code();
CREATE TRIGGER appointment_business_code_immutable BEFORE UPDATE OF code ON medora.appointment
FOR EACH ROW EXECUTE FUNCTION medora.protect_legacy_business_code();

CREATE FUNCTION medora.protect_used_facility_code() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, medora AS $$
BEGIN
    IF OLD.code IS DISTINCT FROM NEW.code AND EXISTS(
        SELECT 1 FROM medora.business_code_counter WHERE facility_id=OLD.id
    ) THEN RAISE EXCEPTION 'Facility code with committed references is immutable'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER used_facility_code_immutable BEFORE UPDATE OF code ON medora.facility
FOR EACH ROW EXECUTE FUNCTION medora.protect_used_facility_code();
