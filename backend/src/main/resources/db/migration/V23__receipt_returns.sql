-- Returning unallocated money to its payer (RETURN_RECEIPT): a payout of a whole unallocated receipt, with no escrow.

-- A receipt being returned, or returned. Back to UNALLOCATED only when its return payout definitively failed.
ALTER TABLE telebirr_receipts DROP CONSTRAINT telebirr_receipts_allocation_check;
ALTER TABLE telebirr_receipts ADD CONSTRAINT telebirr_receipts_allocation_check
    CHECK (allocation IN ('ESCROW', 'UNALLOCATED', 'RETURN'));

CREATE OR REPLACE FUNCTION telebirr_receipts_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'recorded receipts are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.allocation = 'RETURN' THEN
            RAISE EXCEPTION 'a receipt is recorded before it is returned' USING ERRCODE = 'check_violation';
        END IF;
        IF NEW.allocation = 'ESCROW' THEN
            NEW.allocated_at := now();
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.transaction_id, NEW.wallet, NEW.amount, NEW.recorded_by, NEW.recorded_at)
       IS DISTINCT FROM (OLD.transaction_id, OLD.wallet, OLD.amount, OLD.recorded_by, OLD.recorded_at) THEN
        RAISE EXCEPTION 'what a receipt records is immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.allocation = 'ESCROW' THEN
        RAISE EXCEPTION 'receipt % is already allocated', OLD.transaction_id USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.allocation = 'RETURN' AND NEW.allocation <> 'RETURN' THEN
        -- Only a failed return gives the money back to the unallocated queue.
        IF NEW.allocation <> 'UNALLOCATED' OR EXISTS (
            SELECT 1 FROM payment_intents
            WHERE receipt_transaction_id = OLD.transaction_id AND kind = 'RETURN' AND status <> 'FAILED'
        ) THEN
            RAISE EXCEPTION 'receipt % is being returned', OLD.transaction_id USING ERRCODE = 'insufficient_privilege';
        END IF;
    END IF;
    IF NEW.allocation = 'ESCROW' THEN
        NEW.allocated_at := now();
    END IF;
    RETURN NEW;
END
$$;

-- A payout is either an escrow's (RELEASE, REFUND) or a receipt's (RETURN), never both.
ALTER TABLE payment_intents ALTER COLUMN escrow_id DROP NOT NULL;
ALTER TABLE payment_intents ADD COLUMN receipt_transaction_id text REFERENCES telebirr_receipts (transaction_id);
ALTER TABLE payment_intents DROP CONSTRAINT payment_intents_kind_check;
ALTER TABLE payment_intents ADD CONSTRAINT payment_intents_kind_check CHECK (kind IN ('RELEASE', 'REFUND', 'RETURN'));
ALTER TABLE payment_intents ADD CONSTRAINT payment_intents_owner CHECK (
    CASE WHEN kind = 'RETURN' THEN escrow_id IS NULL AND receipt_transaction_id IS NOT NULL
         ELSE escrow_id IS NOT NULL AND receipt_transaction_id IS NULL END
);
CREATE UNIQUE INDEX payment_intents_one_live_return_per_receipt ON payment_intents (receipt_transaction_id)
    WHERE kind = 'RETURN' AND status <> 'FAILED';

-- A return pays out exactly the receipt, from the wallet that received it, and only once the receipt is marked RETURN.
-- What it is for never changes (payment_intents_guard covers the other terms).
CREATE FUNCTION payment_intents_return_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    receipt telebirr_receipts%ROWTYPE;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.receipt_transaction_id IS DISTINCT FROM OLD.receipt_transaction_id THEN
            RAISE EXCEPTION 'payment intent terms are immutable' USING ERRCODE = 'insufficient_privilege';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.kind <> 'RETURN' THEN
        RETURN NEW;
    END IF;
    SELECT * INTO receipt FROM telebirr_receipts WHERE transaction_id = NEW.receipt_transaction_id;
    IF receipt.allocation IS DISTINCT FROM 'RETURN' OR receipt.amount <> NEW.amount
        OR NEW.provider <> 'telebirr:' || receipt.wallet THEN
        RAISE EXCEPTION 'a return pays out exactly receipt %, from its wallet, once it is marked for return',
            NEW.receipt_transaction_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER payment_intents_return_guard
    BEFORE INSERT OR UPDATE ON payment_intents
    FOR EACH ROW EXECUTE FUNCTION payment_intents_return_guard();

-- A receipt is marked RETURN only together with its return payout: checked at commit, once both are written.
CREATE FUNCTION telebirr_receipts_return_has_payout() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.allocation = 'RETURN' AND NOT EXISTS (
        SELECT 1 FROM payment_intents
        WHERE receipt_transaction_id = NEW.transaction_id AND kind = 'RETURN' AND status <> 'FAILED'
    ) THEN
        RAISE EXCEPTION 'receipt % is marked RETURN without a return payout', NEW.transaction_id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER telebirr_receipts_return_has_payout
    AFTER UPDATE ON telebirr_receipts
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION telebirr_receipts_return_has_payout();
