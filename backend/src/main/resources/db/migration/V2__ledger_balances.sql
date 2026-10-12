-- Account balances that stay fast as the ledger grows.
--
-- RUNNING accounts (per-escrow liabilities): a balance row maintained by a trigger on every entry insert, so it
--   always equals the sum of its entries. It can never be written directly, and it may not be negative at COMMIT.
-- SNAPSHOT accounts (high-volume: provider cash, fees, clearing): balance = latest snapshot + entries after it.
--   No row is shared by every transaction, so concurrent postings never queue on a single balance row.

ALTER TABLE ledger_accounts
    ADD COLUMN balance_strategy text NOT NULL DEFAULT 'SNAPSHOT' CHECK (balance_strategy IN ('RUNNING', 'SNAPSHOT'));

-- Monotonic insert order. Snapshots record the highest sequence they cover.
ALTER TABLE ledger_entries ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY;
CREATE UNIQUE INDEX ledger_entries_seq_idx ON ledger_entries (seq);
CREATE INDEX ledger_entries_account_seq_idx ON ledger_entries (account_id, seq);

-- Normal-side sign of an entry: positive when it increases what the account type holds.
CREATE FUNCTION ledger_normal_delta(account_type text, side text, amount bigint) RETURNS bigint
    LANGUAGE sql IMMUTABLE AS
$$
SELECT CASE WHEN (side = 'DEBIT') = (account_type IN ('ASSET', 'EXPENSE')) THEN amount ELSE -amount END
$$;

-- Running balances ------------------------------------------------------------------------------------------------

CREATE TABLE ledger_account_balances (
    account_id uuid PRIMARY KEY REFERENCES ledger_accounts (id),
    balance    bigint      NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION ledger_apply_running_balance() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    account_type text;
    strategy     text;
BEGIN
    SELECT type, balance_strategy INTO account_type, strategy FROM ledger_accounts WHERE id = NEW.account_id;
    IF strategy <> 'RUNNING' THEN
        RETURN NULL;
    END IF;
    INSERT INTO ledger_account_balances AS b (account_id, balance)
    VALUES (NEW.account_id, ledger_normal_delta(account_type, NEW.side, NEW.amount))
    ON CONFLICT (account_id) DO UPDATE SET balance = b.balance + EXCLUDED.balance, updated_at = now();
    RETURN NULL;
END
$$;

CREATE TRIGGER ledger_entries_running_balance
    AFTER INSERT ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_apply_running_balance();

-- Only the entry trigger (nesting depth >= 2) may write balance rows; nothing may delete them.
CREATE FUNCTION ledger_balances_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' OR pg_trigger_depth() < 2 THEN
        RAISE EXCEPTION 'ledger_account_balances is maintained by the ledger only: direct % is not allowed', TG_OP
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER ledger_account_balances_guard
    BEFORE INSERT OR UPDATE OR DELETE ON ledger_account_balances
    FOR EACH ROW EXECUTE FUNCTION ledger_balances_guard();
CREATE TRIGGER ledger_account_balances_no_truncate
    BEFORE TRUNCATE ON ledger_account_balances
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- Checked at COMMIT against the final row, so a transaction may order its entries freely.
CREATE FUNCTION ledger_balances_non_negative() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    final_balance bigint;
BEGIN
    SELECT balance INTO final_balance FROM ledger_account_balances WHERE account_id = NEW.account_id;
    IF final_balance < 0 THEN
        RAISE EXCEPTION 'ledger account % would have a negative balance (%)', NEW.account_id, final_balance
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER ledger_account_balances_non_negative
    AFTER INSERT OR UPDATE ON ledger_account_balances
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_balances_non_negative();

-- Snapshots --------------------------------------------------------------------------------------------------------

CREATE TABLE ledger_balance_snapshots (
    account_id         uuid        NOT NULL REFERENCES ledger_accounts (id),
    through_seq        bigint      NOT NULL CHECK (through_seq > 0),
    debit_minus_credit bigint      NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, through_seq)
);

CREATE TRIGGER ledger_balance_snapshots_append_only
    BEFORE UPDATE OR DELETE ON ledger_balance_snapshots
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER ledger_balance_snapshots_no_truncate
    BEFORE TRUNCATE ON ledger_balance_snapshots
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
