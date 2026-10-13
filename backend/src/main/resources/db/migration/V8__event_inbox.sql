-- Inbox for events pushed to us by payment providers (webhooks) and payment devices (SMS, balances, results).
-- Each event is stored as received, acknowledged at once, and processed later by a handler, exactly once.
--
-- Enforced here, independent of application code:
--   1. An event with a valid signature is stored once per (source, dedupe_key). Events with an invalid signature are
--      kept for forensics but never deduplicated against, so a forged event cannot pre-empt the genuine one.
--   2. What was received (source, key, type, payload, signature verdict, time) never changes; events are never deleted.
--   3. An event is finished once, with an outcome, and an event with an invalid signature can only be REJECTED.
--   4. Attempts only go up.

CREATE TABLE event_inbox (
    id              uuid PRIMARY KEY,
    seq             bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    source          text        NOT NULL CHECK (source ~ '^[a-z][a-z_]*:[a-z0-9][a-z0-9_.-]*$'),
    dedupe_key      text        NOT NULL CHECK (length(dedupe_key) BETWEEN 1 AND 200),
    event_type      text        NOT NULL CHECK (event_type ~ '^[a-z][a-z0-9_.]*$'),
    payload         jsonb       NOT NULL,
    payload_hash    char(64)    NOT NULL,
    signature_valid boolean     NOT NULL,
    received_at     timestamptz NOT NULL DEFAULT now(),
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    processed_at    timestamptz,
    outcome         text CHECK (outcome IN ('PROCESSED', 'IGNORED', 'REJECTED', 'FAILED')),
    CONSTRAINT event_inbox_finished_with_outcome CHECK ((processed_at IS NULL) = (outcome IS NULL)),
    CONSTRAINT event_inbox_invalid_only_rejected CHECK (signature_valid OR outcome IS NULL OR outcome = 'REJECTED')
);

CREATE UNIQUE INDEX event_inbox_dedupe ON event_inbox (source, dedupe_key) WHERE signature_valid;
CREATE INDEX event_inbox_pending_idx ON event_inbox (next_attempt_at, seq) WHERE processed_at IS NULL AND signature_valid;

CREATE FUNCTION event_inbox_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'inbox events are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.seq, NEW.source, NEW.dedupe_key, NEW.event_type, NEW.payload, NEW.payload_hash, NEW.signature_valid,
        NEW.received_at)
       IS DISTINCT FROM
       (OLD.id, OLD.seq, OLD.source, OLD.dedupe_key, OLD.event_type, OLD.payload, OLD.payload_hash, OLD.signature_valid,
        OLD.received_at) THEN
        RAISE EXCEPTION 'a received event is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.processed_at IS NOT NULL THEN
        RAISE EXCEPTION 'inbox event % is already finished', OLD.id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.attempts < OLD.attempts THEN
        RAISE EXCEPTION 'inbox event % attempts cannot go down', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER event_inbox_guard
    BEFORE UPDATE OR DELETE ON event_inbox
    FOR EACH ROW EXECUTE FUNCTION event_inbox_guard();
CREATE TRIGGER event_inbox_no_truncate
    BEFORE TRUNCATE ON event_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
