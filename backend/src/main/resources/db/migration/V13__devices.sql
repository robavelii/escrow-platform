-- Payment devices (the Telebirr USSD Manager phones), their attestations and integrity tickets (DEVICE_GATEWAY_PLAN).
--
-- Enforced here, independent of application code:
--   1. A challenge (nonce) is used once, and at most one attestation is ever recorded per challenge: no replay.
--   2. A device's key and boot identity never change; devices are never deleted.
--   3. A QUARANTINED device becomes ACTIVE again only with an APPROVED 'RELEASE_DEVICE' request for it, used once.
--   4. An integrity ticket lives at most 15 minutes, comes from one passing attestation, and is never changed.
--   5. Attestation records and status changes are append-only.

CREATE TABLE devices (
    id                uuid PRIMARY KEY,
    label             text        NOT NULL CHECK (length(label) BETWEEN 1 AND 100),
    status            text        NOT NULL CHECK (status IN ('ACTIVE', 'QUARANTINED')),
    public_key        bytea       NOT NULL,
    key_fingerprint   char(64)    NOT NULL UNIQUE,
    verified_boot_key text        NOT NULL CHECK (verified_boot_key ~ '^[0-9a-f]*$'),
    enrolled_at       timestamptz NOT NULL DEFAULT now(),
    last_attested_at  timestamptz,
    quarantined_at    timestamptz,
    quarantine_reason text,
    release_approval  uuid REFERENCES approval_requests (id),
    version           bigint      NOT NULL DEFAULT 0,
    CONSTRAINT devices_quarantine_has_reason CHECK ((status = 'QUARANTINED') = (quarantine_reason IS NOT NULL))
);

CREATE TABLE device_status_changes (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    device_id   uuid        NOT NULL REFERENCES devices (id),
    from_status text        NOT NULL,
    to_status   text        NOT NULL,
    reason      text,
    approval_id uuid UNIQUE REFERENCES approval_requests (id),
    changed_at  timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION devices_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'devices are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'ACTIVE' OR NEW.version <> 0 OR NEW.release_approval IS NOT NULL THEN
            RAISE EXCEPTION 'a device must be enrolled ACTIVE at version 0' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.public_key, NEW.key_fingerprint, NEW.verified_boot_key, NEW.enrolled_at)
       IS DISTINCT FROM (OLD.id, OLD.public_key, OLD.key_fingerprint, OLD.verified_boot_key, OLD.enrolled_at) THEN
        RAISE EXCEPTION 'a device''s key and identity are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'device % version must advance by exactly one', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status = 'QUARANTINED' AND NEW.status = 'ACTIVE' THEN
        IF NOT approval_grants(NEW.release_approval, 'RELEASE_DEVICE', jsonb_build_object('deviceId', OLD.id::text))
           OR EXISTS (SELECT 1 FROM device_status_changes WHERE approval_id = NEW.release_approval) THEN
            RAISE EXCEPTION 'device % can leave quarantine only with an unused approved RELEASE_DEVICE request', OLD.id
                USING ERRCODE = 'insufficient_privilege';
        END IF;
    END IF;
    IF NEW.status = 'QUARANTINED' AND OLD.status = 'ACTIVE' THEN
        NEW.quarantined_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE FUNCTION devices_log() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status <> OLD.status THEN
        INSERT INTO device_status_changes (device_id, from_status, to_status, reason, approval_id)
        VALUES (NEW.id, OLD.status, NEW.status, NEW.quarantine_reason,
                CASE WHEN NEW.status = 'ACTIVE' THEN NEW.release_approval END);
    END IF;
    RETURN NULL;
END
$$;

CREATE TRIGGER devices_guard
    BEFORE INSERT OR UPDATE OR DELETE ON devices
    FOR EACH ROW EXECUTE FUNCTION devices_guard();
CREATE TRIGGER devices_log
    AFTER UPDATE ON devices
    FOR EACH ROW EXECUTE FUNCTION devices_log();
CREATE TRIGGER devices_no_truncate
    BEFORE TRUNCATE ON devices
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER device_status_changes_append_only
    BEFORE UPDATE OR DELETE ON device_status_changes
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER device_status_changes_no_truncate
    BEFORE TRUNCATE ON device_status_changes
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE TABLE device_challenges (
    id         uuid PRIMARY KEY,
    nonce      bytea       NOT NULL UNIQUE CHECK (length(nonce) = 32),
    purpose    text        NOT NULL CHECK (purpose IN ('ENROL', 'ATTEST')),
    device_id  uuid REFERENCES devices (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    CHECK (expires_at > created_at),
    CHECK ((purpose = 'ATTEST') = (device_id IS NOT NULL))
);

CREATE FUNCTION device_challenges_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'device challenges are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.nonce, NEW.purpose, NEW.device_id, NEW.created_at, NEW.expires_at)
       IS DISTINCT FROM (OLD.id, OLD.nonce, OLD.purpose, OLD.device_id, OLD.created_at, OLD.expires_at)
       OR OLD.used_at IS NOT NULL OR NEW.used_at IS NULL THEN
        RAISE EXCEPTION 'a device challenge can only be used, once' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER device_challenges_guard
    BEFORE UPDATE OR DELETE ON device_challenges
    FOR EACH ROW EXECUTE FUNCTION device_challenges_guard();
CREATE TRIGGER device_challenges_no_truncate
    BEFORE TRUNCATE ON device_challenges
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE TABLE device_attestations (
    id             uuid PRIMARY KEY,
    device_id      uuid REFERENCES devices (id),
    challenge_id   uuid        NOT NULL UNIQUE REFERENCES device_challenges (id),
    outcome        text        NOT NULL CHECK (outcome IN ('PASSED', 'FAILED')),
    failure        text,
    security_level text,
    os_patch_level integer,
    created_at     timestamptz NOT NULL DEFAULT now(),
    CHECK ((outcome = 'FAILED') = (failure IS NOT NULL))
);

CREATE TRIGGER device_attestations_append_only
    BEFORE UPDATE OR DELETE ON device_attestations
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER device_attestations_no_truncate
    BEFORE TRUNCATE ON device_attestations
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE TABLE integrity_tickets (
    id             uuid PRIMARY KEY,
    device_id      uuid        NOT NULL REFERENCES devices (id),
    attestation_id uuid        NOT NULL UNIQUE REFERENCES device_attestations (id),
    token_hash     char(64)    NOT NULL UNIQUE,
    issued_at      timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    CONSTRAINT integrity_tickets_at_most_15_minutes CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '15 minutes')
);

CREATE INDEX integrity_tickets_device_idx ON integrity_tickets (device_id, expires_at);

CREATE TRIGGER integrity_tickets_append_only
    BEFORE UPDATE OR DELETE ON integrity_tickets
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER integrity_tickets_no_truncate
    BEFORE TRUNCATE ON integrity_tickets
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
