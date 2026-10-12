-- Deadline timers. A timer is a row, not an in-memory schedule, so it survives restarts and any number of workers
-- can claim due timers with FOR UPDATE SKIP LOCKED without firing one twice.

CREATE TABLE escrow_timers (
    id         uuid PRIMARY KEY,
    escrow_id  uuid        NOT NULL REFERENCES escrows (id),
    kind       text        NOT NULL CHECK (kind IN ('DEPOSIT_DEADLINE', 'INSPECTION_DEADLINE')),
    fire_at    timestamptz NOT NULL,
    fired_at   timestamptz,
    outcome    text CHECK (outcome IN ('APPLIED', 'SUPERSEDED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (escrow_id, kind),
    CHECK ((fired_at IS NULL) = (outcome IS NULL))
);

CREATE INDEX escrow_timers_due_idx ON escrow_timers (fire_at) WHERE fired_at IS NULL;

-- A timer's schedule is fixed; it can be fired exactly once and never deleted.
CREATE FUNCTION escrow_timers_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'escrow timers are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.escrow_id, NEW.kind, NEW.fire_at, NEW.created_at)
           IS DISTINCT FROM (OLD.id, OLD.escrow_id, OLD.kind, OLD.fire_at, OLD.created_at)
       OR OLD.fired_at IS NOT NULL THEN
        RAISE EXCEPTION 'an escrow timer can only be fired, once' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER escrow_timers_guard
    BEFORE UPDATE OR DELETE ON escrow_timers
    FOR EACH ROW EXECUTE FUNCTION escrow_timers_guard();
CREATE TRIGGER escrow_timers_no_truncate
    BEFORE TRUNCATE ON escrow_timers
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
