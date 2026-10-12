-- Tamper-evident audit trail.
--
-- Every event belongs to a chain (one per entity). The database assigns its position in the chain and its hash:
--   hash = sha256(prev_hash | entity_type | entity_id | seq | actor | action | before | after | correlation_id | occurred_at)
-- so editing, deleting or reordering any event breaks every later hash in that chain. Periodic Merkle anchors over
-- all events (published outside the database) make even a fully recomputed chain detectable.

CREATE TABLE audit_events (
    id             uuid PRIMARY KEY,
    global_seq     bigint GENERATED ALWAYS AS IDENTITY UNIQUE,
    entity_type    text        NOT NULL CHECK (entity_type ~ '^[a-z][a-z_]*$'),
    entity_id      text        NOT NULL CHECK (length(entity_id) BETWEEN 1 AND 200),
    seq            bigint      NOT NULL,
    actor          text        NOT NULL CHECK (length(actor) BETWEEN 1 AND 200),
    action         text        NOT NULL CHECK (action ~ '^[A-Z][A-Z_]*$'),
    before_state   jsonb,
    after_state    jsonb,
    correlation_id text,
    occurred_at    timestamptz NOT NULL DEFAULT now(),
    prev_hash      char(64)    NOT NULL,
    hash           char(64)    NOT NULL,
    UNIQUE (entity_type, entity_id, seq)
);

CREATE TABLE audit_chain_heads (
    entity_type text     NOT NULL,
    entity_id   text     NOT NULL,
    last_seq    bigint   NOT NULL,
    last_hash   char(64) NOT NULL,
    PRIMARY KEY (entity_type, entity_id)
);

CREATE FUNCTION audit_event_hash(
    prev_hash text, entity_type text, entity_id text, seq bigint, actor text, action text,
    before_state jsonb, after_state jsonb, correlation_id text, occurred_at timestamptz
) RETURNS text
    LANGUAGE sql IMMUTABLE AS
$$
SELECT encode(sha256(convert_to(concat_ws(E'\x1f',
    prev_hash, entity_type, entity_id, seq::text, actor, action,
    coalesce(before_state::text, ''), coalesce(after_state::text, ''), coalesce(correlation_id, ''),
    to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
), 'UTF8')), 'hex')
$$;

-- Assigns seq, prev_hash and hash. Callers cannot choose them: whatever they pass is overwritten.
CREATE FUNCTION audit_chain_append() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    head_seq  bigint;
    head_hash text;
BEGIN
    INSERT INTO audit_chain_heads (entity_type, entity_id, last_seq, last_hash)
    VALUES (NEW.entity_type, NEW.entity_id, 0, repeat('0', 64))
    ON CONFLICT DO NOTHING;

    SELECT last_seq, last_hash INTO head_seq, head_hash
    FROM audit_chain_heads
    WHERE entity_type = NEW.entity_type AND entity_id = NEW.entity_id
    FOR UPDATE;

    NEW.occurred_at := now();
    NEW.seq := head_seq + 1;
    NEW.prev_hash := head_hash;
    NEW.hash := audit_event_hash(NEW.prev_hash, NEW.entity_type, NEW.entity_id, NEW.seq, NEW.actor, NEW.action,
                                 NEW.before_state, NEW.after_state, NEW.correlation_id, NEW.occurred_at);

    UPDATE audit_chain_heads SET last_seq = NEW.seq, last_hash = NEW.hash
    WHERE entity_type = NEW.entity_type AND entity_id = NEW.entity_id;
    RETURN NEW;
END
$$;

CREATE TRIGGER audit_events_chain
    BEFORE INSERT ON audit_events
    FOR EACH ROW EXECUTE FUNCTION audit_chain_append();

CREATE TRIGGER audit_events_append_only
    BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER audit_events_no_truncate
    BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Chain heads are written only by the append trigger (nesting depth >= 2).
CREATE FUNCTION audit_heads_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' OR pg_trigger_depth() < 2 THEN
        RAISE EXCEPTION 'audit_chain_heads is maintained by the audit trail only: direct % is not allowed', TG_OP
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER audit_chain_heads_guard
    BEFORE INSERT OR UPDATE OR DELETE ON audit_chain_heads
    FOR EACH ROW EXECUTE FUNCTION audit_heads_guard();
CREATE TRIGGER audit_chain_heads_no_truncate
    BEFORE TRUNCATE ON audit_chain_heads
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Merkle anchors over consecutive ranges of global_seq.

CREATE TABLE audit_anchors (
    id          uuid PRIMARY KEY,
    from_seq    bigint      NOT NULL CHECK (from_seq > 0),
    through_seq bigint      NOT NULL UNIQUE CHECK (through_seq >= from_seq),
    leaf_count  integer     NOT NULL CHECK (leaf_count > 0),
    merkle_root char(64)    NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TRIGGER audit_anchors_append_only
    BEFORE UPDATE OR DELETE ON audit_anchors
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER audit_anchors_no_truncate
    BEFORE TRUNCATE ON audit_anchors
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
