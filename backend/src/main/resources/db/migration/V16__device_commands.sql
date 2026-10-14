-- Device gateway (roadmap 3.5): Telebirr payouts carried out by a payment device, through signed commands it collects
-- by long poll (DEVICE_GATEWAY_PLAN §3, DEVICE_API.md "Commands").
--
-- Enforced here, independent of application code:
--   1. A wallet's payout device changes only with an approved ASSIGN_PAYOUT_DEVICE request naming that wallet and an
--      ACTIVE device, used once. Assignments are append-only; the latest one per wallet is in force.
--   2. A command is created only for a SUBMITTED payment intent of that wallet, with the intent's amount and recipient,
--      at most one per intent, for the wallet's assigned device, and lives at most 10 minutes. What was signed never
--      changes, and commands are never deleted.
--   3. A device holds at most one open command (queued, or delivered and not yet reported): payouts are sequential.
--   4. A command is delivered once, to an ACTIVE device holding a valid integrity ticket, and at least 60 s before it
--      expires (the device's clock may be up to 60 s ahead of ours). An expired command is never delivered. Delivery
--      and STARTED also need the payout still open and the device still assigned to the wallet; a device pays out
--      from one wallet at a time.
--   5. Acknowledgements come in order (VERIFIED, STARTED, USSD_DONE), once each. The app dials only after the backend
--      has accepted STARTED, and STARTED is accepted only before the command expires, and never once it was given up
--      as EXPIRED or has a result. So a command without STARTED was never dialled, and one given up never will be.
--   6. A result is recorded once. A Telebirr transaction corroborates at most one command, and only a started one.

-- Payment intents of the device gateway are named after the wallet they pay from: `telebirr:main`.
ALTER TABLE payment_intents DROP CONSTRAINT payment_intents_provider_check;
ALTER TABLE payment_intents ADD CONSTRAINT payment_intents_provider_check
    CHECK (provider ~ '^[a-z0-9][a-z0-9_-]*(:[a-z0-9][a-z0-9_-]*)?$');

-- Which device pays out from which wallet ----------------------------------------------------------------------------

CREATE TABLE payout_device_assignments (
    id          uuid PRIMARY KEY,
    seq         bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    wallet      text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    device_id   uuid        NOT NULL REFERENCES devices (id),
    approval_id uuid        NOT NULL UNIQUE REFERENCES approval_requests (id),
    assigned_by text        NOT NULL,
    assigned_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payout_device_assignments_wallet_idx ON payout_device_assignments (wallet, seq DESC);

CREATE FUNCTION payout_device_assignments_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NOT approval_grants(NEW.approval_id, 'ASSIGN_PAYOUT_DEVICE',
                           jsonb_build_object('wallet', NEW.wallet, 'deviceId', NEW.device_id::text)) THEN
        RAISE EXCEPTION 'assigning a payout device needs an approved ASSIGN_PAYOUT_DEVICE request for it'
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM devices WHERE id = NEW.device_id AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'only an ACTIVE device can pay out' USING ERRCODE = 'check_violation';
    END IF;
    -- One wallet per device: its debit SMS must belong to the wallet whose payouts they settle.
    IF EXISTS (SELECT 1 FROM (SELECT DISTINCT ON (wallet) wallet, device_id FROM payout_device_assignments
                              ORDER BY wallet, seq DESC) current
               WHERE current.device_id = NEW.device_id AND current.wallet <> NEW.wallet) THEN
        RAISE EXCEPTION 'the device already pays out from another wallet' USING ERRCODE = 'check_violation';
    END IF;
    NEW.assigned_at := now();
    RETURN NEW;
END
$$;

CREATE TRIGGER payout_device_assignments_guard
    BEFORE INSERT ON payout_device_assignments
    FOR EACH ROW EXECUTE FUNCTION payout_device_assignments_guard();
CREATE TRIGGER payout_device_assignments_append_only
    BEFORE UPDATE OR DELETE ON payout_device_assignments
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER payout_device_assignments_no_truncate
    BEFORE TRUNCATE ON payout_device_assignments
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Commands ------------------------------------------------------------------------------------------------------------

CREATE TABLE device_commands (
    id             uuid PRIMARY KEY,
    device_id      uuid        NOT NULL REFERENCES devices (id),
    wallet         text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    type           text        NOT NULL CHECK (type IN ('PAYOUT')),
    intent_id      uuid        NOT NULL UNIQUE REFERENCES payment_intents (id),
    amount         bigint      NOT NULL CHECK (amount > 0),
    recipient      text        NOT NULL CHECK (recipient ~ '^(2519|09)[0-9]{8}$'),
    -- Held in flight beside the amount until the payout settles: the most Telebirr may charge for it.
    fee_reserve    bigint      NOT NULL CHECK (fee_reserve >= 0),
    command        bytea       NOT NULL CHECK (length(command) BETWEEN 1 AND 4096),
    signature      bytea       NOT NULL CHECK (length(signature) BETWEEN 8 AND 80),
    issued_at      timestamptz NOT NULL,
    expires_at     timestamptz NOT NULL,
    state          text        NOT NULL CHECK (state IN ('QUEUED', 'DELIVERED', 'EXPIRED')),
    created_at     timestamptz NOT NULL DEFAULT now(),
    delivered_at   timestamptz,
    verified_at    timestamptz,
    started_at     timestamptz,
    ussd_done_at   timestamptz,
    expired_at     timestamptz,
    result_status  text CHECK (result_status IN ('SUCCEEDED', 'FAILED', 'UNKNOWN', 'REJECTED')),
    result_reason  text CHECK (length(result_reason) <= 500),
    result_evidence jsonb,
    reported_at    timestamptz,
    -- The debit SMS that corroborates the payout, as the backend parsed it, and what Telebirr charged.
    transaction_id text UNIQUE CHECK (transaction_id ~ '^[A-Z0-9]{10}$'),
    fee            bigint CHECK (fee >= 0),
    corroborated_at timestamptz,
    CONSTRAINT device_commands_lifetime CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '10 minutes'),
    CONSTRAINT device_commands_result_complete CHECK ((result_status IS NULL) = (reported_at IS NULL)),
    CONSTRAINT device_commands_corroboration_complete
        CHECK ((transaction_id IS NULL) = (fee IS NULL) AND (transaction_id IS NULL) = (corroborated_at IS NULL))
);

-- One open command per device: queued, or delivered and not yet reported.
CREATE UNIQUE INDEX device_commands_one_open ON device_commands (device_id)
    WHERE state = 'QUEUED' OR (state = 'DELIVERED' AND result_status IS NULL);

CREATE FUNCTION device_has_valid_ticket(device uuid) RETURNS boolean
    LANGUAGE sql STABLE AS
$$
SELECT EXISTS (SELECT 1 FROM integrity_tickets t JOIN devices d ON d.id = t.device_id
               WHERE t.device_id = device AND d.status = 'ACTIVE' AND t.issued_at <= now() AND t.expires_at > now())
$$;

-- A command may still be delivered and started: its payout is still open (not settled, not given up by operators),
-- and its device still pays out from its wallet.
CREATE FUNCTION device_command_live(command_id uuid) RETURNS boolean
    LANGUAGE sql STABLE AS
$$
SELECT EXISTS (SELECT 1 FROM device_commands c JOIN payment_intents i ON i.id = c.intent_id
               WHERE c.id = command_id AND i.status IN ('SUBMITTED', 'UNKNOWN')
                 AND c.device_id = (SELECT a.device_id FROM payout_device_assignments a
                                    WHERE a.wallet = c.wallet ORDER BY a.seq DESC LIMIT 1))
$$;

CREATE FUNCTION device_commands_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    intent payment_intents%ROWTYPE;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'device commands are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'QUEUED'
           OR (NEW.delivered_at, NEW.verified_at, NEW.started_at, NEW.ussd_done_at, NEW.expired_at, NEW.result_status,
               NEW.result_reason, NEW.result_evidence, NEW.reported_at, NEW.transaction_id, NEW.fee, NEW.corroborated_at)
              IS DISTINCT FROM (NULL::timestamptz, NULL::timestamptz, NULL::timestamptz, NULL::timestamptz, NULL::timestamptz,
                                NULL::text, NULL::text, NULL::jsonb, NULL::timestamptz, NULL::text, NULL::bigint,
                                NULL::timestamptz) THEN
            RAISE EXCEPTION 'a device command starts QUEUED with nothing done' USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.issued_at NOT BETWEEN now() - interval '1 minute' AND now() + interval '1 minute' THEN
            RAISE EXCEPTION 'a device command is issued now' USING ERRCODE = 'check_violation';
        END IF;
        SELECT * INTO intent FROM payment_intents WHERE id = NEW.intent_id;
        IF intent.status IS DISTINCT FROM 'SUBMITTED' THEN
            RAISE EXCEPTION 'a payout command needs a SUBMITTED payment intent' USING ERRCODE = 'check_violation';
        END IF;
        IF intent.provider <> 'telebirr:' || NEW.wallet OR intent.amount <> NEW.amount
           OR intent.destination <> 'telebirr:' || NEW.recipient THEN
            RAISE EXCEPTION 'a payout command must carry its intent''s wallet, amount and recipient'
                USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.device_id IS DISTINCT FROM (SELECT device_id FROM payout_device_assignments
                                           WHERE wallet = NEW.wallet ORDER BY seq DESC LIMIT 1) THEN
            RAISE EXCEPTION 'a payout command goes to the wallet''s assigned device' USING ERRCODE = 'check_violation';
        END IF;
        NEW.created_at := now();
        RETURN NEW;
    END IF;

    IF (NEW.id, NEW.device_id, NEW.wallet, NEW.type, NEW.intent_id, NEW.amount, NEW.recipient, NEW.fee_reserve,
        NEW.command, NEW.signature, NEW.issued_at, NEW.expires_at, NEW.created_at)
       IS DISTINCT FROM (OLD.id, OLD.device_id, OLD.wallet, OLD.type, OLD.intent_id, OLD.amount, OLD.recipient,
                         OLD.fee_reserve, OLD.command, OLD.signature, OLD.issued_at, OLD.expires_at, OLD.created_at) THEN
        RAISE EXCEPTION 'what a device command says is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;

    -- Delivery and giving up.
    IF NEW.state IS DISTINCT FROM OLD.state THEN
        IF OLD.state = 'QUEUED' AND NEW.state = 'DELIVERED' THEN
            IF now() >= OLD.expires_at - interval '60 seconds' THEN
                RAISE EXCEPTION 'device command % is too close to expiry to deliver', OLD.id USING ERRCODE = 'check_violation';
            END IF;
            IF NOT device_has_valid_ticket(OLD.device_id) THEN
                RAISE EXCEPTION 'device commands go only to an ACTIVE device with a valid integrity ticket'
                    USING ERRCODE = 'insufficient_privilege';
            END IF;
            IF NOT device_command_live(OLD.id) THEN
                RAISE EXCEPTION 'device command % is for a settled payout or an unassigned device', OLD.id
                    USING ERRCODE = 'check_violation';
            END IF;
            IF NEW.expired_at IS DISTINCT FROM OLD.expired_at THEN
                RAISE EXCEPTION 'delivery times are set by the database' USING ERRCODE = 'insufficient_privilege';
            END IF;
            NEW.delivered_at := now();
        ELSIF NEW.state = 'EXPIRED' AND (OLD.state = 'QUEUED' OR (OLD.state = 'DELIVERED' AND OLD.started_at IS NULL)) THEN
            IF OLD.state = 'DELIVERED' AND now() < OLD.expires_at THEN
                RAISE EXCEPTION 'delivered command % can be given up only once it has expired', OLD.id
                    USING ERRCODE = 'check_violation';
            END IF;
            IF NEW.delivered_at IS DISTINCT FROM OLD.delivered_at THEN
                RAISE EXCEPTION 'delivery times are set by the database' USING ERRCODE = 'insufficient_privilege';
            END IF;
            NEW.expired_at := now();
        ELSE
            RAISE EXCEPTION 'device command % cannot move from % to %', OLD.id, OLD.state, NEW.state
                USING ERRCODE = 'check_violation';
        END IF;
    ELSIF NEW.delivered_at IS DISTINCT FROM OLD.delivered_at OR NEW.expired_at IS DISTINCT FROM OLD.expired_at THEN
        RAISE EXCEPTION 'delivery times are set by the database' USING ERRCODE = 'insufficient_privilege';
    END IF;

    -- Acknowledgements: in order, once each, from a delivered command.
    IF NEW.verified_at IS DISTINCT FROM OLD.verified_at THEN
        IF OLD.verified_at IS NOT NULL OR NEW.state <> 'DELIVERED' THEN
            RAISE EXCEPTION 'device command % cannot be verified now', OLD.id USING ERRCODE = 'check_violation';
        END IF;
        NEW.verified_at := now();
    END IF;
    IF NEW.started_at IS DISTINCT FROM OLD.started_at THEN
        IF OLD.started_at IS NOT NULL OR NEW.verified_at IS NULL OR NEW.state <> 'DELIVERED' OR now() >= OLD.expires_at
           OR OLD.result_status IS NOT NULL THEN
            RAISE EXCEPTION 'device command % cannot start now', OLD.id USING ERRCODE = 'check_violation';
        END IF;
        IF NOT device_has_valid_ticket(OLD.device_id) THEN
            RAISE EXCEPTION 'a payout starts only on a device with a valid integrity ticket'
                USING ERRCODE = 'insufficient_privilege';
        END IF;
        IF NOT device_command_live(OLD.id) THEN
            RAISE EXCEPTION 'device command % is for a settled payout or an unassigned device', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        NEW.started_at := now();
    END IF;
    IF NEW.ussd_done_at IS DISTINCT FROM OLD.ussd_done_at THEN
        IF OLD.ussd_done_at IS NOT NULL OR NEW.started_at IS NULL THEN
            RAISE EXCEPTION 'device command % cannot finish a USSD session it did not start', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        NEW.ussd_done_at := now();
    END IF;

    -- The device's result, once, for a command it was given.
    IF (NEW.result_status, NEW.result_reason, NEW.result_evidence, NEW.reported_at)
       IS DISTINCT FROM (OLD.result_status, OLD.result_reason, OLD.result_evidence, OLD.reported_at) THEN
        IF OLD.result_status IS NOT NULL OR OLD.delivered_at IS NULL THEN
            RAISE EXCEPTION 'device command % already has a result, or was never delivered', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        NEW.reported_at := now();
    END IF;

    -- Corroboration by the debit SMS, once, for a command the device started.
    IF (NEW.transaction_id, NEW.fee, NEW.corroborated_at) IS DISTINCT FROM (OLD.transaction_id, OLD.fee, OLD.corroborated_at) THEN
        IF OLD.transaction_id IS NOT NULL OR OLD.started_at IS NULL THEN
            RAISE EXCEPTION 'device command % is already corroborated, or never started', OLD.id
                USING ERRCODE = 'check_violation';
        END IF;
        NEW.corroborated_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER device_commands_guard
    BEFORE INSERT OR UPDATE OR DELETE ON device_commands
    FOR EACH ROW EXECUTE FUNCTION device_commands_guard();
CREATE TRIGGER device_commands_no_truncate
    BEFORE TRUNCATE ON device_commands
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- When each device last asked for a command: a device that stopped polling cannot pay out, and payouts wait.
CREATE TABLE device_heartbeats (
    device_id    uuid PRIMARY KEY REFERENCES devices (id),
    last_poll_at timestamptz NOT NULL
);
