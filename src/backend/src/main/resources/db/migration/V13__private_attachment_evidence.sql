-- Preserve uploaded content/context and permit only one accountable archive transition.
CREATE FUNCTION medora.protect_attachment_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        RAISE EXCEPTION 'Attachment evidence is immutable' USING ERRCODE='23514';
    END IF;
    IF (to_jsonb(NEW)-ARRAY['archived','archive_reason','version'])
        IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['archived','archive_reason','version']) THEN
        RAISE EXCEPTION 'Attachment evidence is immutable' USING ERRCODE='23514';
    END IF;
    -- Java 21 Unicode FORMAT ranges also count as invisible padding, including supplementary characters.
    IF OLD.archived OR NOT NEW.archived OR NEW.version IS DISTINCT FROM OLD.version+1
        OR NEW.archive_reason IS NULL OR NEW.archive_reason !~ (
            U&'[^[:space:][:cntrl:]\00A0\2007\202F\00AD\0600-\0605\061C\06DD\070F\0890-\0891\08E2\180E'
            || U&'\200B-\200F\202A-\202E\2060-\2064\2066-\206F\FEFF\FFF9-\FFFB'
            || U&'\+0110BD\+0110CD\+013430-\+01343F\+01BCA0-\+01BCA3\+01D173-\+01D17A\+0E0001\+0E0020-\+0E007F]') THEN
        RAISE EXCEPTION 'Attachment archive requires one versioned transition and a reason' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END; $$;

CREATE TRIGGER attachment_evidence_immutable BEFORE UPDATE OR DELETE ON medora.attachment
FOR EACH ROW EXECUTE FUNCTION medora.protect_attachment_evidence();
