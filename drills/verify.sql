-- What must hold in any escrow database, whatever happened to it: after a crash, a failover or a restore.
-- Every row returned is a violation; an empty result means the database is consistent. Read-only.
--
--   psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -f drills/verify.sql

-- Ledger: every transaction has at least two entries and balances.
SELECT 'unbalanced_transaction' AS violation, t.id::text AS subject,
       format('%s entries, debit %s, credit %s', count(e.id),
              coalesce(sum(e.amount) FILTER (WHERE e.side = 'DEBIT'), 0),
              coalesce(sum(e.amount) FILTER (WHERE e.side = 'CREDIT'), 0)) AS detail
FROM ledger_transactions t LEFT JOIN ledger_entries e ON e.transaction_id = t.id
GROUP BY t.id
HAVING count(e.id) < 2
    OR coalesce(sum(e.amount) FILTER (WHERE e.side = 'DEBIT'), 0) <> coalesce(sum(e.amount) FILTER (WHERE e.side = 'CREDIT'), 0)

UNION ALL
-- Ledger: a running balance equals its account's entries, recomputed.
SELECT 'running_balance_mismatch', a.code,
       format('stored %s, recomputed %s', b.balance, coalesce(sum(ledger_normal_delta(a.type, e.side, e.amount)), 0))
FROM ledger_accounts a
JOIN ledger_account_balances b ON b.account_id = a.id
LEFT JOIN ledger_entries e ON e.account_id = a.id
WHERE a.balance_strategy = 'RUNNING'
GROUP BY a.code, b.balance
HAVING b.balance <> coalesce(sum(ledger_normal_delta(a.type, e.side, e.amount)), 0)

UNION ALL
-- Audit: every event's hash re-derives from its fields, and links to the one before it.
SELECT 'audit_hash_mismatch', format('%s/%s#%s', entity_type, entity_id, seq), 'stored hash is not the hash of the event'
FROM audit_events
WHERE hash <> audit_event_hash(prev_hash, entity_type, entity_id, seq, actor, action, before_state, after_state,
                               correlation_id, occurred_at)

UNION ALL
SELECT 'audit_chain_broken', format('%s/%s#%s', entity_type, entity_id, seq), 'prev_hash or seq does not follow the previous event'
FROM (
    SELECT entity_type, entity_id, seq, prev_hash,
           lag(hash, 1, repeat('0', 64)) OVER w AS expected_prev,
           lag(seq, 1, 0::bigint) OVER w AS previous_seq
    FROM audit_events
    WINDOW w AS (PARTITION BY entity_type, entity_id ORDER BY seq)
) chain
WHERE prev_hash <> expected_prev OR seq <> previous_seq + 1

UNION ALL
SELECT 'audit_head_mismatch', format('%s/%s', h.entity_type, h.entity_id),
       format('head at #%s, last event #%s', h.last_seq, last.seq)
FROM audit_chain_heads h
LEFT JOIN LATERAL (
    SELECT seq, hash FROM audit_events e
    WHERE e.entity_type = h.entity_type AND e.entity_id = h.entity_id
    ORDER BY seq DESC LIMIT 1
) last ON true
WHERE last.seq IS DISTINCT FROM h.last_seq OR last.hash IS DISTINCT FROM h.last_hash

UNION ALL
-- Payouts: nobody is paid twice for the same escrow.
SELECT 'paid_twice', escrow_id::text, format('%s %s intents SUCCEEDED', count(*), kind)
FROM payment_intents WHERE status = 'SUCCEEDED'
GROUP BY escrow_id, kind HAVING count(*) > 1

UNION ALL
-- Payouts: an escrow's state agrees with its payout.
SELECT 'released_without_payout', e.id::text, e.state
FROM escrows e
WHERE e.state = 'RELEASED'
  AND NOT EXISTS (SELECT 1 FROM payment_intents i WHERE i.escrow_id = e.id AND i.kind = 'RELEASE' AND i.status = 'SUCCEEDED')

UNION ALL
SELECT 'refunded_without_payout', e.id::text, e.state
FROM escrows e
WHERE e.state = 'REFUNDED'
  AND NOT EXISTS (SELECT 1 FROM payment_intents i WHERE i.escrow_id = e.id AND i.kind = 'REFUND' AND i.status = 'SUCCEEDED')

UNION ALL
SELECT 'payout_state_disagrees', e.id::text, format('escrow %s, intent %s', e.state, i.status)
FROM escrows e JOIN payment_intents i ON i.escrow_id = e.id AND i.status IN ('SUBMITTED', 'UNKNOWN')
WHERE (i.status = 'UNKNOWN' AND e.state NOT IN ('PAYOUT_UNKNOWN', 'REFUND_UNKNOWN'))
   OR (i.status = 'SUBMITTED' AND e.state NOT IN ('PAYOUT_IN_FLIGHT', 'REFUND_IN_FLIGHT'))

ORDER BY 1, 2;
