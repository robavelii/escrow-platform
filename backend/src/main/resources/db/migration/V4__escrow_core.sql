-- Agreements and the escrow state machine.
--
-- Enforced here, independent of application code:
--   1. Agreement terms are immutable once created; each party's acceptance can be recorded once.
--   2. An escrow's state can only move along an allowed transition, and every change bumps its version by one.
--   3. Agreements and escrows are never deleted.

CREATE TABLE agreements (
    id                 uuid PRIMARY KEY,
    buyer_id           text        NOT NULL CHECK (length(buyer_id) BETWEEN 1 AND 200),
    seller_id          text        NOT NULL CHECK (length(seller_id) BETWEEN 1 AND 200),
    amount             bigint      NOT NULL CHECK (amount > 0),
    currency           char(3)     NOT NULL DEFAULT 'ETB' CHECK (currency = 'ETB'),
    fee_bps            integer     NOT NULL CHECK (fee_bps BETWEEN 0 AND 10000),
    fee_payer          text        NOT NULL CHECK (fee_payer IN ('BUYER', 'SELLER')),
    description        text        NOT NULL CHECK (length(description) BETWEEN 1 AND 2000),
    delivery_deadline  timestamptz NOT NULL,
    inspection_hours   integer     NOT NULL CHECK (inspection_hours BETWEEN 1 AND 720),
    terms_version      text        NOT NULL,
    payout_destination text        NOT NULL CHECK (length(payout_destination) BETWEEN 1 AND 200),
    created_by         text        NOT NULL,
    buyer_accepted_at  timestamptz,
    seller_accepted_at timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now(),
    CHECK (buyer_id <> seller_id)
);

CREATE FUNCTION agreements_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'agreements are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.buyer_id, NEW.seller_id, NEW.amount, NEW.currency, NEW.fee_bps, NEW.fee_payer, NEW.description,
        NEW.delivery_deadline, NEW.inspection_hours, NEW.terms_version, NEW.payout_destination, NEW.created_by,
        NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.buyer_id, OLD.seller_id, OLD.amount, OLD.currency, OLD.fee_bps, OLD.fee_payer, OLD.description,
        OLD.delivery_deadline, OLD.inspection_hours, OLD.terms_version, OLD.payout_destination, OLD.created_by,
        OLD.created_at) THEN
        RAISE EXCEPTION 'agreement terms are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (OLD.buyer_accepted_at IS NOT NULL AND NEW.buyer_accepted_at IS DISTINCT FROM OLD.buyer_accepted_at)
        OR (OLD.seller_accepted_at IS NOT NULL AND NEW.seller_accepted_at IS DISTINCT FROM OLD.seller_accepted_at) THEN
        RAISE EXCEPTION 'an acceptance cannot be changed or withdrawn' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER agreements_immutable
    BEFORE UPDATE OR DELETE ON agreements
    FOR EACH ROW EXECUTE FUNCTION agreements_guard();
CREATE TRIGGER agreements_no_truncate
    BEFORE TRUNCATE ON agreements
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- The allowed transitions; the application's table must match it exactly (checked by a test).
CREATE TABLE escrow_transitions (
    event      text NOT NULL,
    from_state text NOT NULL,
    to_state   text NOT NULL,
    PRIMARY KEY (event, from_state)
);

INSERT INTO escrow_transitions (event, from_state, to_state) VALUES
    ('BOTH_ACCEPTED', 'DRAFT', 'AWAITING_DEPOSIT'),
    ('CANCELLED', 'DRAFT', 'CANCELLED'),
    ('CANCELLED', 'AWAITING_DEPOSIT', 'CANCELLED'),
    ('DEPOSIT_DEADLINE_PASSED', 'AWAITING_DEPOSIT', 'EXPIRED'),
    ('DEPOSIT_CONFIRMED', 'AWAITING_DEPOSIT', 'FUNDED'),
    ('DEPOSIT_CONFIRMED', 'DEPOSIT_REVIEW', 'FUNDED'),
    ('DEPOSIT_MISMATCH', 'AWAITING_DEPOSIT', 'DEPOSIT_REVIEW'),
    ('DEPOSIT_REJECTED', 'DEPOSIT_REVIEW', 'CANCELLED'),
    ('DELIVERED', 'FUNDED', 'DELIVERED'),
    ('RECEIPT_CONFIRMED', 'FUNDED', 'RELEASE_PENDING'),
    ('RECEIPT_CONFIRMED', 'DELIVERED', 'RELEASE_PENDING'),
    ('INSPECTION_ELAPSED', 'DELIVERED', 'RELEASE_PENDING'),
    ('DISPUTE_OPENED', 'FUNDED', 'DISPUTED'),
    ('DISPUTE_OPENED', 'DELIVERED', 'DISPUTED'),
    ('RESOLVED_RELEASE', 'DISPUTED', 'RELEASE_PENDING'),
    ('RESOLVED_REFUND', 'DISPUTED', 'REFUND_PENDING'),
    ('REFUND_AGREED', 'FUNDED', 'REFUND_PENDING'),
    ('PAYOUT_SUBMITTED', 'RELEASE_PENDING', 'PAYOUT_IN_FLIGHT'),
    ('PAYOUT_CONFIRMED', 'PAYOUT_IN_FLIGHT', 'RELEASED'),
    ('PAYOUT_CONFIRMED', 'PAYOUT_UNKNOWN', 'RELEASED'),
    ('PAYOUT_OUTCOME_UNKNOWN', 'PAYOUT_IN_FLIGHT', 'PAYOUT_UNKNOWN'),
    ('PAYOUT_FAILED', 'PAYOUT_IN_FLIGHT', 'RELEASE_PENDING'),
    ('PAYOUT_FAILED', 'PAYOUT_UNKNOWN', 'RELEASE_PENDING'),
    ('REFUND_SUBMITTED', 'REFUND_PENDING', 'REFUND_IN_FLIGHT'),
    ('REFUND_CONFIRMED', 'REFUND_IN_FLIGHT', 'REFUNDED'),
    ('REFUND_CONFIRMED', 'REFUND_UNKNOWN', 'REFUNDED'),
    ('REFUND_OUTCOME_UNKNOWN', 'REFUND_IN_FLIGHT', 'REFUND_UNKNOWN'),
    ('REFUND_FAILED', 'REFUND_IN_FLIGHT', 'REFUND_PENDING'),
    ('REFUND_FAILED', 'REFUND_UNKNOWN', 'REFUND_PENDING');

CREATE TRIGGER escrow_transitions_append_only
    BEFORE UPDATE OR DELETE ON escrow_transitions
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();

CREATE TABLE escrows (
    id           uuid PRIMARY KEY,
    agreement_id uuid        NOT NULL UNIQUE REFERENCES agreements (id),
    state        text        NOT NULL CHECK (state IN (
        'DRAFT', 'AWAITING_DEPOSIT', 'DEPOSIT_REVIEW', 'FUNDED', 'DELIVERED', 'DISPUTED',
        'RELEASE_PENDING', 'PAYOUT_IN_FLIGHT', 'PAYOUT_UNKNOWN', 'RELEASED',
        'REFUND_PENDING', 'REFUND_IN_FLIGHT', 'REFUND_UNKNOWN', 'REFUNDED',
        'CANCELLED', 'EXPIRED')),
    version      bigint      NOT NULL DEFAULT 0,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CHECK (version >= 0)
);

CREATE INDEX escrows_state_idx ON escrows (state);

CREATE FUNCTION escrows_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'escrows are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'DRAFT' OR NEW.version <> 0 THEN
            RAISE EXCEPTION 'an escrow must start in DRAFT at version 0' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.id <> OLD.id OR NEW.agreement_id <> OLD.agreement_id OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'escrow identity is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'escrow % version must advance by exactly one (% -> %)', OLD.id, OLD.version, NEW.version
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM escrow_transitions WHERE from_state = OLD.state AND to_state = NEW.state) THEN
        RAISE EXCEPTION 'escrow % cannot move from % to %', OLD.id, OLD.state, NEW.state
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER escrows_state_machine
    BEFORE INSERT OR UPDATE OR DELETE ON escrows
    FOR EACH ROW EXECUTE FUNCTION escrows_guard();
CREATE TRIGGER escrows_no_truncate
    BEFORE TRUNCATE ON escrows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Transactional outbox: written in the same transaction as the change, published later by a relay (roadmap 2.x).
CREATE TABLE outbox_events (
    id             uuid PRIMARY KEY,
    global_seq     bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    aggregate_type text        NOT NULL,
    aggregate_id   text        NOT NULL,
    event_type     text        NOT NULL,
    payload        jsonb       NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    published_at   timestamptz
);

CREATE INDEX outbox_events_unpublished_idx ON outbox_events (global_seq) WHERE published_at IS NULL;

CREATE FUNCTION outbox_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'outbox events are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.aggregate_type, NEW.aggregate_id, NEW.event_type, NEW.payload, NEW.created_at)
           IS DISTINCT FROM (OLD.id, OLD.aggregate_type, OLD.aggregate_id, OLD.event_type, OLD.payload, OLD.created_at)
       OR OLD.published_at IS NOT NULL THEN
        RAISE EXCEPTION 'an outbox event can only be marked published, once' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER outbox_events_guard
    BEFORE UPDATE OR DELETE ON outbox_events
    FOR EACH ROW EXECUTE FUNCTION outbox_guard();
