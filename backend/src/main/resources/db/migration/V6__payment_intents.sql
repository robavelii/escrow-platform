-- Payment intents: one row per attempt to pay money out of an escrow (release to the seller, refund to the buyer).
--
-- Enforced here, independent of application code:
--   1. An intent's terms (escrow, kind, amount, provider, destination) never change, and intents are never deleted.
--   2. Status moves only along payment_intent_transitions, and every change bumps the version by one. Nothing leads
--      back to PENDING or SUBMITTED, so an intent is handed to a provider at most once; a retry is a new intent.
--   3. At most one intent per escrow and kind is live or succeeded. Only a FAILED intent (one the provider guarantees
--      was not executed) frees the slot for a new one.
--   4. A provider reference is recorded once and never changed, is unique per provider, and a SUCCEEDED intent has one.
--   5. Submission and completion times are set by the database, not by the caller.

CREATE TABLE payment_intents (
    id                 uuid PRIMARY KEY,
    escrow_id          uuid        NOT NULL REFERENCES escrows (id),
    kind               text        NOT NULL CHECK (kind IN ('RELEASE', 'REFUND')),
    amount             bigint      NOT NULL CHECK (amount > 0),
    currency           char(3)     NOT NULL DEFAULT 'ETB' CHECK (currency = 'ETB'),
    provider           text        NOT NULL CHECK (provider ~ '^[a-z0-9][a-z0-9_-]*$'),
    destination        text        NOT NULL CHECK (length(destination) BETWEEN 1 AND 200),
    status             text        NOT NULL CHECK (status IN ('PENDING', 'SUBMITTED', 'UNKNOWN', 'SUCCEEDED', 'FAILED')),
    provider_reference text CHECK (length(provider_reference) BETWEEN 1 AND 200),
    version            bigint      NOT NULL DEFAULT 0,
    created_by         text        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    submitted_at       timestamptz,
    completed_at       timestamptz,
    updated_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (provider, provider_reference),
    CONSTRAINT payment_intents_success_has_reference CHECK (status <> 'SUCCEEDED' OR provider_reference IS NOT NULL),
    CHECK (version >= 0)
);

CREATE UNIQUE INDEX payment_intents_one_live_per_escrow_kind ON payment_intents (escrow_id, kind) WHERE status <> 'FAILED';
CREATE INDEX payment_intents_open_idx ON payment_intents (status, updated_at) WHERE status IN ('PENDING', 'SUBMITTED', 'UNKNOWN');

-- The allowed status changes; the application's table must match it exactly (checked by a test).
CREATE TABLE payment_intent_transitions (
    from_status text NOT NULL,
    to_status   text NOT NULL,
    PRIMARY KEY (from_status, to_status)
);

INSERT INTO payment_intent_transitions (from_status, to_status) VALUES
    ('PENDING', 'SUBMITTED'),
    ('PENDING', 'FAILED'),
    ('SUBMITTED', 'SUCCEEDED'),
    ('SUBMITTED', 'FAILED'),
    ('SUBMITTED', 'UNKNOWN'),
    ('UNKNOWN', 'SUCCEEDED'),
    ('UNKNOWN', 'FAILED');

CREATE TRIGGER payment_intent_transitions_append_only
    BEFORE UPDATE OR DELETE ON payment_intent_transitions
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER payment_intent_transitions_no_truncate
    BEFORE TRUNCATE ON payment_intent_transitions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE FUNCTION payment_intents_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payment intents are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.version <> 0 OR NEW.provider_reference IS NOT NULL THEN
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
        -- Staying put is only for recording the reference of a payout the provider accepted but has not settled.
        IF OLD.status NOT IN ('SUBMITTED', 'UNKNOWN') OR OLD.provider_reference IS NOT NULL
            OR NEW.provider_reference IS NULL THEN
            RAISE EXCEPTION 'payment intent % can only stay % to record its provider reference', OLD.id, OLD.status
                USING ERRCODE = 'check_violation';
        END IF;
    ELSIF NOT EXISTS (SELECT 1 FROM payment_intent_transitions WHERE from_status = OLD.status AND to_status = NEW.status) THEN
        RAISE EXCEPTION 'payment intent % cannot move from % to %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = 'check_violation';
    END IF;
    NEW.submitted_at := CASE WHEN OLD.status = 'PENDING' AND NEW.status = 'SUBMITTED' THEN now() ELSE OLD.submitted_at END;
    NEW.completed_at := CASE WHEN NEW.status IN ('SUCCEEDED', 'FAILED') THEN now() END;
    NEW.updated_at := now();
    RETURN NEW;
END
$$;

CREATE TRIGGER payment_intents_guard
    BEFORE INSERT OR UPDATE OR DELETE ON payment_intents
    FOR EACH ROW EXECUTE FUNCTION payment_intents_guard();
CREATE TRIGGER payment_intents_no_truncate
    BEFORE TRUNCATE ON payment_intents
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
