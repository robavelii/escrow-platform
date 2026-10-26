-- One operator may lower a limit alone (POST /admin/v1/controls/limits/{name}/lower): a lower limit only holds money
-- back, like the kill switch. Raising one still needs an approved SET_LIMIT request. A lowering is logged with no
-- approval; who did it and why are in the audit trail.
ALTER TABLE ops_limit_changes ALTER COLUMN approval_id DROP NOT NULL;

CREATE OR REPLACE FUNCTION ops_limits_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'limits are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.name <> OLD.name THEN
        RAISE EXCEPTION 'a limit''s name is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.approval_id IS NULL THEN
        IF NOT (NEW.value < OLD.value AND NEW.value > 0) THEN
            RAISE EXCEPTION 'without an approved SET_LIMIT request, limit % can only be lowered', NEW.name
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    ELSIF NOT approval_grants(NEW.approval_id, 'SET_LIMIT', jsonb_build_object('name', NEW.name, 'value', NEW.value)) THEN
        RAISE EXCEPTION 'changing limit % needs an approved SET_LIMIT request', NEW.name
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END
$$;
