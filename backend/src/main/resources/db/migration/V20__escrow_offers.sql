-- Escrow offers (roadmap 4.3): one party proposes terms and shares a one-time invite code; the counterparty claims the
-- offer with the code, and only then is the agreement created, with both parties known. The code itself is never
-- stored, only its SHA-256.
--
-- Enforced here, independent of application code:
--   1. The terms of an offer never change; offers are never deleted.
--   2. An offer ends once: claimed (by someone other than its creator, into exactly one escrow) or withdrawn.

CREATE TABLE escrow_offers (
    id                  uuid PRIMARY KEY,
    created_by          text        NOT NULL CHECK (created_by ~ '^user:[0-9a-f-]{36}$'),
    creator_role        text        NOT NULL CHECK (creator_role IN ('BUYER', 'SELLER')),
    amount              bigint      NOT NULL CHECK (amount > 0),
    fee_payer           text        NOT NULL CHECK (fee_payer IN ('BUYER', 'SELLER')),
    description         text        NOT NULL CHECK (length(description) BETWEEN 1 AND 2000),
    delivery_deadline   timestamptz NOT NULL,
    inspection_hours    integer     NOT NULL CHECK (inspection_hours BETWEEN 1 AND 720),
    -- The creator's Telebirr number: where the seller is paid, or the buyer refunded.
    creator_destination text        NOT NULL CHECK (creator_destination ~ '^telebirr:(09[0-9]{8}|2519[0-9]{8})$'),
    invite_hash         char(64)    NOT NULL UNIQUE,
    expires_at          timestamptz NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT now(),
    claimed_by          text CHECK (claimed_by ~ '^user:[0-9a-f-]{36}$'),
    claimed_at          timestamptz,
    escrow_id           uuid UNIQUE REFERENCES escrows (id),
    withdrawn_at        timestamptz,
    CONSTRAINT escrow_offers_claimed CHECK ((claimed_by IS NULL) = (claimed_at IS NULL) AND (claimed_by IS NULL) = (escrow_id IS NULL)),
    CONSTRAINT escrow_offers_not_self CHECK (claimed_by IS DISTINCT FROM created_by),
    CONSTRAINT escrow_offers_ends_once CHECK (claimed_at IS NULL OR withdrawn_at IS NULL),
    CONSTRAINT escrow_offers_expiry CHECK (expires_at > created_at)
);

CREATE INDEX escrow_offers_creator_idx ON escrow_offers (created_by, created_at DESC);

CREATE FUNCTION escrow_offers_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'offers are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.created_by, NEW.creator_role, NEW.amount, NEW.fee_payer, NEW.description, NEW.delivery_deadline,
        NEW.inspection_hours, NEW.creator_destination, NEW.invite_hash, NEW.expires_at, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.created_by, OLD.creator_role, OLD.amount, OLD.fee_payer, OLD.description, OLD.delivery_deadline,
        OLD.inspection_hours, OLD.creator_destination, OLD.invite_hash, OLD.expires_at, OLD.created_at) THEN
        RAISE EXCEPTION 'the terms of an offer are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.claimed_at IS NOT NULL OR OLD.withdrawn_at IS NOT NULL THEN
        RAISE EXCEPTION 'offer % has already ended', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER escrow_offers_guard
    BEFORE UPDATE OR DELETE ON escrow_offers
    FOR EACH ROW EXECUTE FUNCTION escrow_offers_guard();
CREATE TRIGGER escrow_offers_no_truncate
    BEFORE TRUNCATE ON escrow_offers
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
