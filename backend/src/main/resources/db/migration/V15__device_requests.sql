-- Device requests over HTTP (roadmap 3.5, DEVICE_API.md): one-time enrolment codes and single-use request nonces.
--
-- Enforced here, independent of application code:
--   1. An enrolment code is stored only as a hash, lives at most an hour, names the operator who issued it, and is used
--      at most once: the use is recorded whatever the enrolment's outcome, and only then may a device be attached.
--      Codes are never deleted.
--   2. A request nonce is accepted once per device: the primary key refuses a replay.

CREATE TABLE enrolment_codes (
    id         uuid PRIMARY KEY,
    code_hash  char(64)    NOT NULL UNIQUE,
    issued_by  text        NOT NULL CHECK (length(issued_by) BETWEEN 1 AND 200),
    issued_at  timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    used_at    timestamptz,
    device_id  uuid REFERENCES devices (id),
    CONSTRAINT enrolment_code_lifetime CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '1 hour'),
    CONSTRAINT enrolment_code_device_after_use CHECK (device_id IS NULL OR used_at IS NOT NULL)
);

CREATE INDEX enrolment_codes_open_idx ON enrolment_codes (issued_by, expires_at) WHERE used_at IS NULL;

CREATE FUNCTION enrolment_codes_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'enrolment codes are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.code_hash, NEW.issued_by, NEW.issued_at, NEW.expires_at)
       IS DISTINCT FROM (OLD.id, OLD.code_hash, OLD.issued_by, OLD.issued_at, OLD.expires_at) THEN
        RAISE EXCEPTION 'an enrolment code is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.used_at IS NOT NULL AND NEW.used_at IS DISTINCT FROM OLD.used_at THEN
        RAISE EXCEPTION 'enrolment code % is already used', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.device_id IS NOT NULL AND NEW.device_id IS DISTINCT FROM OLD.device_id THEN
        RAISE EXCEPTION 'enrolment code % already enrolled a device', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.used_at IS NULL AND NEW.used_at IS NOT NULL THEN
        NEW.used_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER enrolment_codes_guard
    BEFORE UPDATE OR DELETE ON enrolment_codes
    FOR EACH ROW EXECUTE FUNCTION enrolment_codes_guard();
CREATE TRIGGER enrolment_codes_no_truncate
    BEFORE TRUNCATE ON enrolment_codes
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Nonces of signed device requests. A request's timestamp must be within 60 s of the server's clock, so a nonce older
-- than that window can never be replayed; rows are pruned after 10 minutes.
CREATE TABLE device_request_nonces (
    device_id uuid        NOT NULL REFERENCES devices (id),
    nonce     bytea       NOT NULL CHECK (length(nonce) = 16),
    seen_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (device_id, nonce)
);

CREATE INDEX device_request_nonces_seen_idx ON device_request_nonces (seen_at);
