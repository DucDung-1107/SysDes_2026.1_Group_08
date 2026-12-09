-- Operational references are stable labels, not statutory invoice numbers.
-- Counters are transactional and scoped by entity kind, clinic and clinic year.
CREATE TABLE medora.business_code_counter (
    kind VARCHAR(16) NOT NULL CHECK (kind IN ('PATIENT', 'APPOINTMENT')),
    facility_id UUID NOT NULL REFERENCES medora.facility(id),
    code_year INTEGER NOT NULL CHECK (code_year BETWEEN 1900 AND 9999),
    last_value BIGINT NOT NULL CHECK (last_value > 0),
    PRIMARY KEY (kind, facility_id, code_year)
);

ALTER TABLE medora.patient ALTER COLUMN code TYPE VARCHAR(80);
ALTER TABLE medora.patient ADD COLUMN legacy_code VARCHAR(40) UNIQUE;
ALTER TABLE medora.appointment ADD COLUMN code VARCHAR(80);

-- Preserve old PT-UUID references as aliases. Do not touch existing custom codes
-- or any signed clinical, completed encounter or financial evidence rows.
WITH numbered AS (
    SELECT p.id, p.code AS old_code, f.code AS facility_code,
        extract(year FROM p.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::integer AS code_year,
        row_number() OVER (PARTITION BY p.facility_id,
            extract(year FROM p.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')
            ORDER BY p.created_at, p.id) AS sequence
    FROM medora.patient p JOIN medora.facility f ON f.id = p.facility_id
)
UPDATE medora.patient p SET legacy_code = n.old_code,
    code = 'BN-' || n.facility_code || '-' || n.code_year || '-' ||
        lpad(n.sequence::text, greatest(6, length(n.sequence::text)), '0')
FROM numbered n WHERE p.id = n.id
    AND n.old_code ~ '^PT-[0-9a-fA-F-]{36}$';

WITH numbered AS (
    SELECT a.id, f.code AS facility_code,
        extract(year FROM a.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::integer AS code_year,
        row_number() OVER (PARTITION BY a.facility_id,
            extract(year FROM a.created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')
            ORDER BY a.created_at, a.id) AS sequence
    FROM medora.appointment a JOIN medora.facility f ON f.id = a.facility_id
)
UPDATE medora.appointment a SET code = 'LH-' || n.facility_code || '-' || n.code_year || '-' ||
    lpad(n.sequence::text, greatest(6, length(n.sequence::text)), '0')
FROM numbered n WHERE a.id = n.id;

ALTER TABLE medora.appointment ALTER COLUMN code SET NOT NULL;
ALTER TABLE medora.appointment ADD CONSTRAINT uq_appointment_code UNIQUE (code);

INSERT INTO medora.business_code_counter(kind, facility_id, code_year, last_value)
SELECT 'PATIENT', facility_id,
    extract(year FROM created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::integer, count(*)
FROM medora.patient GROUP BY facility_id, extract(year FROM created_at AT TIME ZONE 'Asia/Ho_Chi_Minh');

INSERT INTO medora.business_code_counter(kind, facility_id, code_year, last_value)
SELECT 'APPOINTMENT', facility_id,
    extract(year FROM created_at AT TIME ZONE 'Asia/Ho_Chi_Minh')::integer, count(*)
FROM medora.appointment GROUP BY facility_id, extract(year FROM created_at AT TIME ZONE 'Asia/Ho_Chi_Minh');
