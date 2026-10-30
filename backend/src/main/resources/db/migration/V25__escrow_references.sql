-- A short reference per escrow, for people (docs/REDESIGN.md, C2): customers quote it to support, operators search and
-- allocate by it. It names an escrow; it grants nothing (every read still checks the caller is a party or an operator).
--
-- Enforced here, independent of application code:
--   1. Every escrow has one, set when it is created: ESC- and 8 Crockford base-32 characters (no I, L, O or U).
--   2. No two escrows share one.
--   3. It never changes.

-- 8 characters from 40 random bits of a v4 UUID (bytes 0-5, 9 and 10: none carries the version or variant bits that
-- reach the low 5 bits used here). A collision is retried, so the unique index only ever catches a race.
CREATE FUNCTION escrow_new_reference() RETURNS text
    LANGUAGE plpgsql VOLATILE AS
$$
DECLARE
    alphabet CONSTANT text := '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
    bytes    bytea;
    code     text;
    i        int;
BEGIN
    LOOP
        bytes := uuid_send(gen_random_uuid());
        code := '';
        FOREACH i IN ARRAY ARRAY [0, 1, 2, 3, 4, 5, 9, 10] LOOP
            code := code || substr(alphabet, get_byte(bytes, i) % 32 + 1, 1);
        END LOOP;
        code := 'ESC-' || substr(code, 1, 4) || '-' || substr(code, 5, 4);
        EXIT WHEN NOT EXISTS (SELECT 1 FROM escrows WHERE reference = code);
    END LOOP;
    RETURN code;
END
$$;

ALTER TABLE escrows ADD COLUMN reference text;

-- Existing escrows get theirs one row at a time, so each check sees the ones given before it. The state-machine guard
-- is off for the backfill only: it would refuse an update that does not advance the version.
ALTER TABLE escrows DISABLE TRIGGER escrows_state_machine;
DO
$$
DECLARE
    row record;
BEGIN
    FOR row IN SELECT id FROM escrows ORDER BY id LOOP
        UPDATE escrows SET reference = escrow_new_reference() WHERE id = row.id;
    END LOOP;
END
$$;
ALTER TABLE escrows ENABLE TRIGGER escrows_state_machine;

ALTER TABLE escrows
    ALTER COLUMN reference SET DEFAULT escrow_new_reference(),
    ALTER COLUMN reference SET NOT NULL,
    ADD CONSTRAINT escrows_reference_format CHECK (reference ~ '^ESC-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$');
CREATE UNIQUE INDEX escrows_reference_key ON escrows (reference);

CREATE OR REPLACE FUNCTION escrows_guard() RETURNS trigger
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
    IF NEW.id <> OLD.id OR NEW.agreement_id <> OLD.agreement_id OR NEW.created_at <> OLD.created_at
        OR NEW.reference IS DISTINCT FROM OLD.reference THEN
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
