-- Deposit-by-reference: a buyer pays our wallet, then submits the provider's transaction reference. The claim is verified
-- against the provider's receipt and checked against the escrow before it can fund anything (VERIFY_ET_PLAN §4).
--
-- Enforced here, independent of application code:
--   1. One claim per (provider, reference), ever: a receipt can fund at most one escrow.
--   2. What was claimed (escrow, provider, reference, submitter, time) never changes; claims are never deleted.
--   3. Status moves PENDING ⇄ VERIFYING → ACCEPTED | REJECTED | REVIEW, and a decided claim never changes again.
--   4. A decided claim has a decision code; an ACCEPTED one has the receipt evidence it was accepted on.

CREATE TABLE deposit_claims (
    id                uuid PRIMARY KEY,
    escrow_id         uuid        NOT NULL REFERENCES escrows (id),
    provider          text        NOT NULL CHECK (provider ~ '^[a-z][a-z0-9_]*$'),
    reference         text        NOT NULL CHECK (reference ~ '^[A-Z0-9]{6,40}$'),
    submitted_by      text        NOT NULL CHECK (length(submitted_by) BETWEEN 1 AND 200),
    submitted_at      timestamptz NOT NULL DEFAULT now(),
    status            text        NOT NULL CHECK (status IN ('PENDING', 'VERIFYING', 'ACCEPTED', 'REJECTED', 'REVIEW')),
    verify_request_id text CHECK (length(verify_request_id) BETWEEN 1 AND 200),
    next_check_at     timestamptz NOT NULL DEFAULT now(),
    not_found_at      timestamptz,
    attempts          integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_error        text,
    decision          text CHECK (decision ~ '^[a-z][a-z_]*$'),
    decision_reason   text,
    decided_at        timestamptz,
    evidence          jsonb,
    version           bigint      NOT NULL DEFAULT 0,
    UNIQUE (provider, reference),
    CONSTRAINT deposit_claims_decided CHECK ((status IN ('ACCEPTED', 'REJECTED', 'REVIEW')) = (decision IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT deposit_claims_accepted_on_evidence CHECK (status <> 'ACCEPTED' OR evidence IS NOT NULL)
);

CREATE INDEX deposit_claims_due_idx ON deposit_claims (next_check_at) WHERE status IN ('PENDING', 'VERIFYING');
CREATE INDEX deposit_claims_escrow_idx ON deposit_claims (escrow_id);

CREATE FUNCTION deposit_claims_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'deposit claims are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.version <> 0 OR NEW.decision IS NOT NULL OR NEW.evidence IS NOT NULL THEN
            RAISE EXCEPTION 'a deposit claim must start PENDING and undecided' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.id, NEW.escrow_id, NEW.provider, NEW.reference, NEW.submitted_by, NEW.submitted_at)
       IS DISTINCT FROM (OLD.id, OLD.escrow_id, OLD.provider, OLD.reference, OLD.submitted_by, OLD.submitted_at) THEN
        RAISE EXCEPTION 'what a deposit claim claims is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.status IN ('ACCEPTED', 'REJECTED', 'REVIEW') THEN
        RAISE EXCEPTION 'deposit claim % is already %', OLD.id, OLD.status USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'deposit claim % version must advance by exactly one', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.attempts < OLD.attempts THEN
        RAISE EXCEPTION 'deposit claim % attempts cannot go down', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status IN ('ACCEPTED', 'REJECTED', 'REVIEW') THEN
        NEW.decided_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER deposit_claims_guard
    BEFORE INSERT OR UPDATE OR DELETE ON deposit_claims
    FOR EACH ROW EXECUTE FUNCTION deposit_claims_guard();
CREATE TRIGGER deposit_claims_no_truncate
    BEFORE TRUNCATE ON deposit_claims
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
