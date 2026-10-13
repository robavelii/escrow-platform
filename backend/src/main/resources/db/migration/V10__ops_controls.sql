-- Operational controls: maker-checker approvals, system flags (kill switches) and limits.
--
-- Enforced here, independent of application code:
--   1. An approval is decided once, and an APPROVED or REJECTED decision is made by someone other than the requester.
--      Only the requester can cancel. What was requested never changes; requests are never deleted.
--   2. Moving a flag to its unsafe value (e.g. resuming payouts) needs an APPROVED 'SET_FLAG' request for exactly that
--      change. Moving it to its safe value (pausing) is one person's call: it is an emergency action.
--   3. Changing a limit needs an APPROVED 'SET_LIMIT' request for exactly that value.
--   4. Marking an UNKNOWN payout as not executed needs an APPROVED 'PAYOUT_NOT_EXECUTED' request for that intent.
--   5. Each approval authorises one change: the change logs reference it under a UNIQUE constraint.

CREATE TABLE approval_requests (
    id            uuid PRIMARY KEY,
    action        text        NOT NULL CHECK (action ~ '^[A-Z][A-Z_]*$'),
    payload       jsonb       NOT NULL,
    reason        text        NOT NULL CHECK (length(reason) BETWEEN 1 AND 2000),
    requested_by  text        NOT NULL CHECK (length(requested_by) BETWEEN 1 AND 200),
    requested_at  timestamptz NOT NULL DEFAULT now(),
    status        text        NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    decided_by    text,
    decided_at    timestamptz,
    decision_note text,
    CONSTRAINT approval_decided_once CHECK ((status = 'PENDING') = (decided_by IS NULL AND decided_at IS NULL)),
    CONSTRAINT approval_needs_two_people CHECK (status IN ('PENDING', 'CANCELLED') OR decided_by <> requested_by),
    CONSTRAINT approval_cancelled_by_requester CHECK (status <> 'CANCELLED' OR decided_by = requested_by)
);

CREATE INDEX approval_requests_pending_idx ON approval_requests (requested_at) WHERE status = 'PENDING';

CREATE FUNCTION approval_requests_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'approval requests are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' THEN
            RAISE EXCEPTION 'an approval request must start PENDING' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.action, NEW.payload, NEW.reason, NEW.requested_by, NEW.requested_at)
       IS DISTINCT FROM (OLD.id, OLD.action, OLD.payload, OLD.reason, OLD.requested_by, OLD.requested_at) THEN
        RAISE EXCEPTION 'an approval request is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'approval request % is already %', OLD.id, OLD.status USING ERRCODE = 'insufficient_privilege';
    END IF;
    NEW.decided_at := now();
    RETURN NEW;
END
$$;

CREATE TRIGGER approval_requests_guard
    BEFORE INSERT OR UPDATE OR DELETE ON approval_requests
    FOR EACH ROW EXECUTE FUNCTION approval_requests_guard();
CREATE TRIGGER approval_requests_no_truncate
    BEFORE TRUNCATE ON approval_requests
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- True when [approval] is an APPROVED request for [wanted_action] whose payload contains [wanted].
CREATE FUNCTION approval_grants(approval uuid, wanted_action text, wanted jsonb) RETURNS boolean
    LANGUAGE sql STABLE AS
$$
SELECT EXISTS (SELECT 1 FROM approval_requests
               WHERE id = approval AND status = 'APPROVED' AND action = wanted_action AND payload @> wanted)
$$;

-- System flags --------------------------------------------------------------------------------------------------------

CREATE TABLE system_flags (
    key         text PRIMARY KEY CHECK (key ~ '^[a-z][a-z_]*$'),
    enabled     boolean     NOT NULL,
    safe_value  boolean     NOT NULL,
    reason      text,
    updated_by  text        NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    approval_id uuid REFERENCES approval_requests (id)
);

CREATE TABLE system_flag_changes (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    key         text        NOT NULL REFERENCES system_flags (key),
    enabled     boolean     NOT NULL,
    changed_by  text        NOT NULL,
    reason      text,
    approval_id uuid UNIQUE REFERENCES approval_requests (id),
    changed_at  timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION system_flags_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'system flags are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.key <> OLD.key OR NEW.safe_value <> OLD.safe_value THEN
        RAISE EXCEPTION 'a system flag''s identity is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.enabled IS DISTINCT FROM OLD.enabled AND NEW.enabled <> NEW.safe_value
       AND NOT approval_grants(NEW.approval_id, 'SET_FLAG', jsonb_build_object('key', NEW.key, 'enabled', NEW.enabled)) THEN
        RAISE EXCEPTION 'setting % to % needs an approved SET_FLAG request', NEW.key, NEW.enabled
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.enabled = NEW.safe_value THEN
        NEW.approval_id := NULL;
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END
$$;

CREATE FUNCTION system_flags_log() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    INSERT INTO system_flag_changes (key, enabled, changed_by, reason, approval_id)
    VALUES (NEW.key, NEW.enabled, NEW.updated_by, NEW.reason, NEW.approval_id);
    RETURN NULL;
END
$$;

CREATE TRIGGER system_flags_guard
    BEFORE UPDATE OR DELETE ON system_flags
    FOR EACH ROW EXECUTE FUNCTION system_flags_guard();
CREATE TRIGGER system_flags_log
    AFTER UPDATE ON system_flags
    FOR EACH ROW EXECUTE FUNCTION system_flags_log();
CREATE TRIGGER system_flags_no_truncate
    BEFORE TRUNCATE ON system_flags
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER system_flag_changes_append_only
    BEFORE UPDATE OR DELETE ON system_flag_changes
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER system_flag_changes_no_truncate
    BEFORE TRUNCATE ON system_flag_changes
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

INSERT INTO system_flags (key, enabled, safe_value, reason, updated_by) VALUES
    ('payouts_paused', false, true, 'initial', 'system:migration');

-- Limits ---------------------------------------------------------------------------------------------------------------

-- Seeded once from configuration by the application; every later change goes through maker-checker.
CREATE TABLE ops_limits (
    name        text PRIMARY KEY CHECK (name ~ '^[A-Z][A-Z_]*$'),
    value       bigint      NOT NULL CHECK (value > 0),
    updated_by  text        NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now(),
    approval_id uuid REFERENCES approval_requests (id)
);

CREATE TABLE ops_limit_changes (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name        text        NOT NULL REFERENCES ops_limits (name),
    value       bigint      NOT NULL,
    changed_by  text        NOT NULL,
    approval_id uuid        NOT NULL UNIQUE REFERENCES approval_requests (id),
    changed_at  timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION ops_limits_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'limits are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.name <> OLD.name THEN
        RAISE EXCEPTION 'a limit''s name is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NOT approval_grants(NEW.approval_id, 'SET_LIMIT', jsonb_build_object('name', NEW.name, 'value', NEW.value)) THEN
        RAISE EXCEPTION 'changing limit % needs an approved SET_LIMIT request', NEW.name
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    NEW.updated_at := now();
    RETURN NEW;
END
$$;

CREATE FUNCTION ops_limits_log() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    INSERT INTO ops_limit_changes (name, value, changed_by, approval_id)
    VALUES (NEW.name, NEW.value, NEW.updated_by, NEW.approval_id);
    RETURN NULL;
END
$$;

CREATE TRIGGER ops_limits_guard
    BEFORE UPDATE OR DELETE ON ops_limits
    FOR EACH ROW EXECUTE FUNCTION ops_limits_guard();
CREATE TRIGGER ops_limits_log
    AFTER UPDATE ON ops_limits
    FOR EACH ROW EXECUTE FUNCTION ops_limits_log();
CREATE TRIGGER ops_limits_no_truncate
    BEFORE TRUNCATE ON ops_limits
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ops_limit_changes_append_only
    BEFORE UPDATE OR DELETE ON ops_limit_changes
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ops_limit_changes_no_truncate
    BEFORE TRUNCATE ON ops_limit_changes
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Payouts reserved per local calendar day, for the daily payout limit. Reserved in the payout transaction with a
-- conditional increment, released when a payout definitively fails.
CREATE TABLE ops_daily_payouts (
    day   date   PRIMARY KEY,
    total bigint NOT NULL DEFAULT 0 CHECK (total >= 0)
);

CREATE TRIGGER ops_daily_payouts_no_delete
    BEFORE DELETE ON ops_daily_payouts
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ops_daily_payouts_no_truncate
    BEFORE TRUNCATE ON ops_daily_payouts
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- UNKNOWN payouts can only be marked not executed with a second operator's approval --------------------------------

ALTER TABLE payment_intents
    ADD COLUMN resolved_by_approval uuid UNIQUE REFERENCES approval_requests (id);

CREATE OR REPLACE FUNCTION payment_intents_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payment intents are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.version <> 0 OR NEW.provider_reference IS NOT NULL
            OR NEW.resolved_by_approval IS NOT NULL THEN
            RAISE EXCEPTION 'a payment intent must start PENDING at version 0 without a provider reference'
                USING ERRCODE = 'check_violation';
        END IF;
        NEW.submitted_at := NULL;
        NEW.completed_at := NULL;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.escrow_id, NEW.kind, NEW.amount, NEW.currency, NEW.provider, NEW.destination, NEW.created_by,
        NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.escrow_id, OLD.kind, OLD.amount, OLD.currency, OLD.provider, OLD.destination, OLD.created_by,
        OLD.created_at) THEN
        RAISE EXCEPTION 'payment intent terms are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.provider_reference IS NOT NULL AND NEW.provider_reference IS DISTINCT FROM OLD.provider_reference THEN
        RAISE EXCEPTION 'payment intent % already has a provider reference', OLD.id
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'payment intent % version must advance by exactly one (% -> %)', OLD.id, OLD.version, NEW.version
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status = OLD.status THEN
        IF OLD.status NOT IN ('SUBMITTED', 'UNKNOWN') OR OLD.provider_reference IS NOT NULL
            OR NEW.provider_reference IS NULL THEN
            RAISE EXCEPTION 'payment intent % can only stay % to record its provider reference', OLD.id, OLD.status
                USING ERRCODE = 'check_violation';
        END IF;
    ELSIF NOT EXISTS (SELECT 1 FROM payment_intent_transitions WHERE from_status = OLD.status AND to_status = NEW.status) THEN
        RAISE EXCEPTION 'payment intent % cannot move from % to %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status = 'UNKNOWN' AND NEW.status = 'FAILED' THEN
        IF NOT approval_grants(NEW.resolved_by_approval, 'PAYOUT_NOT_EXECUTED', jsonb_build_object('intentId', OLD.id::text)) THEN
            RAISE EXCEPTION 'payment intent % is UNKNOWN: marking it not executed needs an approved PAYOUT_NOT_EXECUTED request', OLD.id
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    ELSIF NEW.resolved_by_approval IS DISTINCT FROM OLD.resolved_by_approval THEN
        RAISE EXCEPTION 'payment intent % can only reference an approval when an UNKNOWN payout is marked not executed', OLD.id
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    NEW.submitted_at := CASE WHEN OLD.status = 'PENDING' AND NEW.status = 'SUBMITTED' THEN now() ELSE OLD.submitted_at END;
    NEW.completed_at := CASE WHEN NEW.status IN ('SUCCEEDED', 'FAILED') THEN now() END;
    NEW.updated_at := now();
    RETURN NEW;
END
$$;
