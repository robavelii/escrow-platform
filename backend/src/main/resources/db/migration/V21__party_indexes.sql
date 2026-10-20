-- A customer's escrows are found by party (EscrowService.forParty: buyer_id = :actor OR seller_id = :actor). Without
-- these, every GET /v1/escrows read the whole agreements table: the load test (drills/README.md) found throughput
-- falling as agreements grew. Postgres combines the two with a BitmapOr.
CREATE INDEX agreements_buyer_idx ON agreements (buyer_id);
CREATE INDEX agreements_seller_idx ON agreements (seller_id);
