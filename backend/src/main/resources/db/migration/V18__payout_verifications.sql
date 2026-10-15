-- Verify.ET payout evidence (VERIFY_ET_PLAN §5): while a Verify.ET key is configured, the debit SMS that corroborates a
-- device payout is checked against Telebirr's own receipt before the payout counts as SUCCEEDED.
--
-- Enforced here, independent of application code:
--   1. One debit SMS is checked for at most one payout, and a payout has one SMS under check.
--   2. What is checked (payout, transaction, fee) never changes; checks are never deleted.
--   3. A check is decided once: VERIFIED (only with the receipt as evidence), MISMATCH or NOT_FOUND. A missing receipt
--      is NOT_FOUND, never proof that the payout was not sent.

CREATE TABLE payout_verifications (
    command_id      uuid PRIMARY KEY REFERENCES device_commands (id),
    transaction_id  text        NOT NULL UNIQUE CHECK (transaction_id ~ '^[A-Z0-9]{10}$'),
    fee             bigint      NOT NULL CHECK (fee >= 0),
    status          text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'VERIFIED', 'MISMATCH', 'NOT_FOUND')),
    request_id      text CHECK (length(request_id) BETWEEN 1 AND 200),
    next_check_at   timestamptz NOT NULL DEFAULT now(),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    not_found_since timestamptz,
    last_error      text CHECK (length(last_error) <= 1000),
    alerted_at      timestamptz,
    decision_reason text CHECK (length(decision_reason) BETWEEN 1 AND 1000),
    evidence        jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    decided_at      timestamptz,
    version         bigint      NOT NULL DEFAULT 0,
    CONSTRAINT payout_verifications_decided CHECK ((status = 'PENDING') = (decided_at IS NULL AND decision_reason IS NULL)),
    CONSTRAINT payout_verifications_verified_on_evidence CHECK (status <> 'VERIFIED' OR evidence IS NOT NULL)
);

CREATE INDEX payout_verifications_due_idx ON payout_verifications (next_check_at) WHERE status = 'PENDING';

CREATE FUNCTION payout_verifications_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'payout verifications are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NEW.version <> 0 OR NEW.evidence IS NOT NULL THEN
            RAISE EXCEPTION 'a payout verification starts PENDING' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.command_id, NEW.transaction_id, NEW.fee, NEW.created_at)
       IS DISTINCT FROM (OLD.command_id, OLD.transaction_id, OLD.fee, OLD.created_at) THEN
        RAISE EXCEPTION 'what a payout verification checks is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.status <> 'PENDING' THEN
        RAISE EXCEPTION 'payout verification % is already %', OLD.command_id, OLD.status USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'payout verification % version must advance by exactly one', OLD.command_id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.attempts < OLD.attempts THEN
        RAISE EXCEPTION 'payout verification % attempts cannot go down', OLD.command_id USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.status <> 'PENDING' THEN
        NEW.decided_at := now();
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER payout_verifications_guard
    BEFORE INSERT OR UPDATE OR DELETE ON payout_verifications
    FOR EACH ROW EXECUTE FUNCTION payout_verifications_guard();
CREATE TRIGGER payout_verifications_no_truncate
    BEFORE TRUNCATE ON payout_verifications
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
