-- Where a refund is paid. Optional: agreements created before this column, or without one, are refunded by an operator.
-- Like the payout destination it is part of the agreed terms, so the immutability guard is extended to cover it.
-- Adding a nullable column without a default is a catalog-only change: no table rewrite, a brief exclusive lock.

ALTER TABLE agreements
    ADD COLUMN refund_destination text CHECK (length(refund_destination) BETWEEN 1 AND 200);

CREATE OR REPLACE FUNCTION agreements_guard() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'agreements are never deleted' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (NEW.id, NEW.buyer_id, NEW.seller_id, NEW.amount, NEW.currency, NEW.fee_bps, NEW.fee_payer, NEW.description,
        NEW.delivery_deadline, NEW.inspection_hours, NEW.terms_version, NEW.payout_destination, NEW.refund_destination,
        NEW.created_by, NEW.created_at)
       IS DISTINCT FROM
       (OLD.id, OLD.buyer_id, OLD.seller_id, OLD.amount, OLD.currency, OLD.fee_bps, OLD.fee_payer, OLD.description,
        OLD.delivery_deadline, OLD.inspection_hours, OLD.terms_version, OLD.payout_destination, OLD.refund_destination,
        OLD.created_by, OLD.created_at) THEN
        RAISE EXCEPTION 'agreement terms are immutable' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF (OLD.buyer_accepted_at IS NOT NULL AND NEW.buyer_accepted_at IS DISTINCT FROM OLD.buyer_accepted_at)
        OR (OLD.seller_accepted_at IS NOT NULL AND NEW.seller_accepted_at IS DISTINCT FROM OLD.seller_accepted_at) THEN
        RAISE EXCEPTION 'an acceptance cannot be changed or withdrawn' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END
$$;
