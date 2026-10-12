-- Double-entry ledger. Amounts are integer centimes (1 ETB = 100). The platform is ETB-only.
--
-- Invariants enforced here, independent of application code:
--   1. Every transaction balances (sum of debits = sum of credits) and has at least two entries. Checked at COMMIT.
--   2. Accounts, transactions and entries are append-only: UPDATE, DELETE and TRUNCATE are rejected.
--   3. Amounts are strictly positive integers; currency is ETB.
--   4. A transaction's idempotency key is unique.

CREATE TABLE ledger_accounts (
    id         uuid PRIMARY KEY,
    code       text        NOT NULL UNIQUE CHECK (code ~ '^[a-z][a-z_]*(:[a-z0-9][a-z0-9_-]*)+$'),
    type       text        NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'CLEARING', 'REVENUE', 'EXPENSE', 'EQUITY')),
    currency   char(3)     NOT NULL DEFAULT 'ETB' CHECK (currency = 'ETB'),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE ledger_transactions (
    id              uuid PRIMARY KEY,
    idempotency_key text        NOT NULL UNIQUE CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    request_hash    char(64)    NOT NULL,
    kind            text        NOT NULL CHECK (kind ~ '^[A-Z][A-Z_]*$'),
    escrow_id       uuid,
    description     text,
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ledger_transactions_escrow_idx ON ledger_transactions (escrow_id) WHERE escrow_id IS NOT NULL;

CREATE TABLE ledger_entries (
    id             uuid PRIMARY KEY,
    transaction_id uuid        NOT NULL REFERENCES ledger_transactions (id),
    account_id     uuid        NOT NULL REFERENCES ledger_accounts (id),
    side           text        NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount         bigint      NOT NULL CHECK (amount > 0),
    created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ledger_entries_transaction_idx ON ledger_entries (transaction_id);
CREATE INDEX ledger_entries_account_idx ON ledger_entries (account_id, created_at);

-- 1. Balance check, deferred to COMMIT so a transaction and its entries can be inserted in any order.

CREATE FUNCTION ledger_assert_balanced(txn uuid) RETURNS void
    LANGUAGE plpgsql AS
$$
DECLARE
    entry_count  bigint;
    total_debit  numeric;
    total_credit numeric;
BEGIN
    SELECT count(*),
           coalesce(sum(amount) FILTER (WHERE side = 'DEBIT'), 0),
           coalesce(sum(amount) FILTER (WHERE side = 'CREDIT'), 0)
    INTO entry_count, total_debit, total_credit
    FROM ledger_entries
    WHERE transaction_id = txn;

    IF entry_count < 2 THEN
        RAISE EXCEPTION 'ledger transaction % has % entries; at least 2 are required', txn, entry_count
            USING ERRCODE = 'check_violation';
    END IF;
    IF total_debit <> total_credit THEN
        RAISE EXCEPTION 'ledger transaction % is unbalanced: debits % <> credits %', txn, total_debit, total_credit
            USING ERRCODE = 'check_violation';
    END IF;
END
$$;

CREATE FUNCTION ledger_check_transaction() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ledger_assert_balanced(NEW.id);
    RETURN NULL;
END
$$;

CREATE FUNCTION ledger_check_entry() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    PERFORM ledger_assert_balanced(NEW.transaction_id);
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER ledger_transactions_balanced
    AFTER INSERT ON ledger_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_transaction();

CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_entry();

-- 2. Append-only.

CREATE FUNCTION ledger_reject_mutation() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END
$$;

CREATE TRIGGER ledger_accounts_append_only
    BEFORE UPDATE OR DELETE ON ledger_accounts
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ledger_accounts_no_truncate
    BEFORE TRUNCATE ON ledger_accounts
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE TRIGGER ledger_transactions_append_only
    BEFORE UPDATE OR DELETE ON ledger_transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ledger_transactions_no_truncate
    BEFORE TRUNCATE ON ledger_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

CREATE TRIGGER ledger_entries_append_only
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
