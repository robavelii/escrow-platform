-- Receipts an operator records from evidence, with a second operator's approval (RECORD_RECEIPT): money that reached a
-- wallet but that neither the device (no balance delta confirmed it) nor a verified reference recorded. The approval
-- holds the evidence; wallet reconciliation catches a receipt recorded for money that is not there.
ALTER TABLE telebirr_receipts DROP CONSTRAINT telebirr_receipts_recorded_by_check;
ALTER TABLE telebirr_receipts ADD CONSTRAINT telebirr_receipts_recorded_by_check
    CHECK (recorded_by IN ('DEVICE', 'REFERENCE', 'OPERATOR'));
