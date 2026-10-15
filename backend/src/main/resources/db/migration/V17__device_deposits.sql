-- Device deposits (DEVICE_GATEWAY_PLAN §2): a buyer sends a unique amount to our Telebirr wallet, the payment phone
-- reports the credit SMS and checks the balance before and after, and the backend funds the escrow only when the
-- balance rose by at least what every credit SMS in between claims.
--
-- Enforced here, independent of application code:
--   1. A unique amount identifies one waiting escrow: no two unreleased amounts are equal on a wallet. An amount is
--      released once and never handed back.
--   2. A Telebirr transaction is recorded in the ledger once, ever, whichever path saw it first (device SMS or
--      deposit-by-reference). Once allocated to an escrow it stays there; an unallocated one can be allocated once.
--   3. A credit SMS is decided once; decided credits never change. Nothing here is ever deleted.

-- Unique amounts ---------------------------------------------------------------------------------------------------

-- What the buyer must send: the deposit less 1..99 centimes. The platform absorbs the difference, so a buyer never
-- pays more than the agreed deposit.
CREATE TABLE device_deposit_amounts (
    id             uuid PRIMARY KEY,
    escrow_id      uuid        NOT NULL REFERENCES escrows (id),
    wallet         text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    deposit        bigint      NOT NULL CHECK (deposit > 0),
    amount         bigint      NOT NULL CHECK (amount > 0 AND deposit - amount BETWEEN 1 AND 99),
    -- The buyer's Telebirr number, as a local 09… number: a credit from anyone else does not fund.
    buyer_msisdn   text        NOT NULL CHECK (buyer_msisdn ~ '^09[0-9]{8}$'),
    assigned_at    timestamptz NOT NULL DEFAULT now(),
    released_at    timestamptz,
    release_reason text CHECK (release_reason IN ('FUNDED', 'CLOSED')),
    CONSTRAINT device_deposit_amounts_released CHECK ((released_at IS NULL) = (release_reason IS NULL))
);

CREATE UNIQUE INDEX device_deposit_amounts_live_amount_idx ON device_deposit_amounts (wallet, amount) WHERE released_at IS NULL;
CREATE UNIQUE INDEX device_deposit_amounts_live_escrow_idx ON device_deposit_amounts (escrow_id) WHERE released_at IS NULL;
CREATE INDEX device_deposit_amounts_recent_idx ON device_deposit_amounts (wallet, amount, released_at);

CREATE FUNCTION device_deposit_amounts_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'device deposit amounts are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.released_at IS NOT NULL THEN
            RAISE EXCEPTION 'a device deposit amount starts unreleased' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.escrow_id, NEW.wallet, NEW.deposit, NEW.amount, NEW.buyer_msisdn, NEW.assigned_at)
       IS DISTINCT FROM (OLD.id, OLD.escrow_id, OLD.wallet, OLD.deposit, OLD.amount, OLD.buyer_msisdn, OLD.assigned_at) THEN
        RAISE EXCEPTION 'a device deposit amount is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.released_at IS NOT NULL THEN
        RAISE EXCEPTION 'device deposit amount % is already released', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.released_at IS NOT NULL THEN
        NEW.released_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER device_deposit_amounts_guard
    BEFORE INSERT OR UPDATE OR DELETE ON device_deposit_amounts
    FOR EACH ROW EXECUTE FUNCTION device_deposit_amounts_guard();
CREATE TRIGGER device_deposit_amounts_no_truncate
    BEFORE TRUNCATE ON device_deposit_amounts
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Recorded receipts ----------------------------------------------------------------------------------------------------

-- Every Telebirr transaction the ledger has recorded as money into a wallet. The deposit-by-reference path and the
-- device path both claim a transaction here before posting, so the same money is never recorded twice.
CREATE TABLE telebirr_receipts (
    transaction_id text PRIMARY KEY CHECK (transaction_id ~ '^[A-Z0-9]{6,40}$'),
    wallet         text        NOT NULL CHECK (wallet ~ '^[a-z0-9][a-z0-9_-]*$'),
    amount         bigint      NOT NULL CHECK (amount > 0),
    -- DEVICE: a credit SMS confirmed by a balance delta. REFERENCE: a receipt verified by reference (Verify.ET).
    recorded_by    text        NOT NULL CHECK (recorded_by IN ('DEVICE', 'REFERENCE')),
    allocation     text        NOT NULL CHECK (allocation IN ('ESCROW', 'UNALLOCATED')),
    escrow_id      uuid REFERENCES escrows (id),
    recorded_at    timestamptz NOT NULL DEFAULT now(),
    allocated_at   timestamptz,
    CONSTRAINT telebirr_receipts_allocated CHECK ((allocation = 'ESCROW') = (escrow_id IS NOT NULL AND allocated_at IS NOT NULL))
);

CREATE INDEX telebirr_receipts_unallocated_idx ON telebirr_receipts (wallet) WHERE allocation = 'UNALLOCATED';

CREATE FUNCTION telebirr_receipts_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'recorded receipts are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.allocation = 'ESCROW' THEN
            NEW.allocated_at := now();
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.transaction_id, NEW.wallet, NEW.amount, NEW.recorded_by, NEW.recorded_at)
       IS DISTINCT FROM (OLD.transaction_id, OLD.wallet, OLD.amount, OLD.recorded_by, OLD.recorded_at) THEN
        RAISE EXCEPTION 'what a receipt records is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.allocation = 'ESCROW' THEN
        RAISE EXCEPTION 'receipt % is already allocated', OLD.transaction_id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.allocation = 'ESCROW' THEN
        NEW.allocated_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER telebirr_receipts_guard
    BEFORE INSERT OR UPDATE OR DELETE ON telebirr_receipts
    FOR EACH ROW EXECUTE FUNCTION telebirr_receipts_guard();
CREATE TRIGGER telebirr_receipts_no_truncate
    BEFORE TRUNCATE ON telebirr_receipts
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Credit SMS -------------------------------------------------------------------------------------------------------

-- One row per credit SMS stored in the inbox, and what was decided about it.
--   FUNDED          the balance delta confirmed it and its unique amount and sender identified a waiting escrow
--   UNALLOCATED     confirmed, but it fits no escrow: recorded as an unallocated receipt for an operator
--   UNCORROBORATED  no balance delta confirms it: no money is recorded, an operator is alerted
--   DUPLICATE       its transaction was already recorded (another device, or deposit-by-reference)
--   UNREADABLE      not a usable credit SMS (no transaction number)
CREATE TABLE device_credits (
    -- No foreign key: event_inbox must stay truncate-proof by its own trigger, and rows are only ever made from it.
    inbox_event_id     uuid PRIMARY KEY,
    source             text        NOT NULL CHECK (source ~ '^device:[0-9a-f-]{36}$'),
    received_at        timestamptz NOT NULL,
    status             text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'FUNDED', 'UNALLOCATED', 'UNCORROBORATED', 'DUPLICATE', 'UNREADABLE')),
    transaction_id     text CHECK (transaction_id ~ '^[A-Z0-9]{10}$'),
    amount             bigint CHECK (amount > 0),
    escrow_id          uuid REFERENCES escrows (id),
    before_observation uuid REFERENCES wallet_balance_observations (id),
    after_observation  uuid REFERENCES wallet_balance_observations (id),
    next_check_at      timestamptz NOT NULL DEFAULT now(),
    decision_reason    text CHECK (length(decision_reason) BETWEEN 1 AND 1000),
    decided_at         timestamptz,
    version            bigint      NOT NULL DEFAULT 0,
    CONSTRAINT device_credits_decided CHECK ((status = 'PENDING') = (decided_at IS NULL AND decision_reason IS NULL)),
    CONSTRAINT device_credits_funded CHECK (status <> 'FUNDED' OR (escrow_id IS NOT NULL AND before_observation IS NOT NULL
                                                                   AND after_observation IS NOT NULL)),
    CONSTRAINT device_credits_recorded CHECK (status NOT IN ('FUNDED', 'UNALLOCATED') OR (transaction_id IS NOT NULL AND amount IS NOT NULL))
);

CREATE INDEX device_credits_due_idx ON device_credits (next_check_at) WHERE status = 'PENDING';

CREATE FUNCTION device_credits_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'device credits are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.version <> 0 THEN
            RAISE EXCEPTION 'a device credit starts PENDING' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.inbox_event_id, NEW.source, NEW.received_at) IS DISTINCT FROM (OLD.inbox_event_id, OLD.source, OLD.received_at) THEN
        RAISE EXCEPTION 'a device credit''s origin is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'device credit % is already %', OLD.inbox_event_id, OLD.status USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'device credit % version must advance by exactly one', OLD.inbox_event_id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> 'PENDING' THEN
        NEW.decided_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER device_credits_guard
    BEFORE INSERT OR UPDATE OR DELETE ON device_credits
    FOR EACH ROW EXECUTE FUNCTION device_credits_guard();
CREATE TRIGGER device_credits_no_truncate
    BEFORE TRUNCATE ON device_credits
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE INDEX wallet_balance_observations_device_idx ON wallet_balance_observations (observed_by, recorded_at) WHERE source = 'DEVICE_USSD';
CREATE INDEX event_inbox_device_credits_idx ON event_inbox (source, received_at) WHERE event_type = 'telebirr.sms.credit';
