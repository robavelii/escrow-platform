# Load, chaos and recovery drills

Roadmap 5.2. What each drill proves, how to run it, and what it last showed.

## What must always hold

`verify.sql` returns every violation of the invariants that must survive any crash, failover or restore; an empty
result means the database is consistent. It is read-only:

```sh
psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -f drills/verify.sql
```

| Check | Means |
|---|---|
| `unbalanced_transaction` | A ledger transaction with fewer than two entries, or debits ≠ credits |
| `running_balance_mismatch` | A running balance that does not equal its entries, recomputed |
| `audit_hash_mismatch`, `audit_chain_broken`, `audit_head_mismatch` | An audit event altered, removed or reordered |
| `paid_twice` | Two successful payouts of the same kind for one escrow, or two returns of one receipt |
| `released_without_payout`, `refunded_without_payout`, `payout_state_disagrees` | An escrow's state and its payout disagree |
| `return_state_disagrees` | A receipt marked for return without exactly one return payout that has not failed, or the reverse |

## Recovery drills: `./gradlew drill` (backend/)

Run in CI on every backend change (`.github/workflows/backend.yml`). Needs Docker.

1. **Worker kill mid-payout.** The boot jar pays 30 escrows through a simulator that takes 2 s per payout and is
   killed with SIGKILL once a few are paid and one is in flight, then started again. Passes when every escrow has
   exactly one payout, the one in flight is never submitted again and ends `UNKNOWN` (its confirmation died with the
   simulator; a real provider remembers, and the resolver settles it), the rest are paid once, and `verify.sql` is
   clean. Process logs: `backend/build/libs/drill-payout-crash-*.log`.
2. **Restore.** The database the first drill left is dumped (`pg_dump -Fc`) and restored into an empty one. Passes
   when the restored copy is clean under `verify.sql` and identical (row counts, money by side, escrow and payout
   states, every audit chain head). Then the restored copy is tampered with (an audit event and a ledger entry,
   bypassing the append-only triggers as only a superuser can) and `verify.sql` must report both.

3. **Primary failover.** A primary and a synchronous standby with staging's configuration
   (`infra/staging/postgres/`), and the boot jar on staging's two-host database URL paying 40 escrows. Once a few are
   paid the primary is killed (SIGKILL) and the standby promoted, as `bin/db-failover` does. Passes when no payout
   that succeeded before the kill is lost (synchronous replication), every escrow is paid exactly once, and
   `verify.sql` is clean on the new primary. Reports the time from the kill to the first payout on the new primary.
4. **Point-in-time recovery.** On staging's primary configuration, a base backup is taken as `bin/pg-backup` takes
   it, escrows are funded, the moment is noted, more are funded. A fresh server restores the backup with staging's
   `restore-entrypoint.sh` and replays the WAL archive to that moment. Passes when it holds exactly what existed at
   that moment (ledger, escrow states, audit chain heads), none of what came after, and `verify.sql` is clean.

The drills run Postgres as staging does but in containers on one machine. The same procedures were also run by hand
on a copy of the staging compose stack (`db-setup` on a database with data, failover, a deploy while failed over,
`pg-backup`, `db-rebuild`, restore to a moment); on the staging server itself they still need to be run once.

## Load test: k6 against core-api

Targets (IMPLEMENTATION_PLAN §2): 2,000 req/s at peak, p99 under 300 ms for non-payment endpoints, no failed requests.
`load/core-api.js` runs two scenarios at a fixed arrival rate:

- **browse**: `GET /v1/me`, `/v1/escrows`, `/v1/offers` at `RATE` per second;
- **deals**: `DEALS` per second, each offer → claim → accept → cancel (four writes, each with an Idempotency-Key).

It fails when a threshold is crossed. Customer tokens come from `load/issuer.py`, a throwaway issuer (discovery
document and JWKS) with a key made for the run: point the backend at it, never a real deployment.

```sh
# 1. Tokens, and the issuer serving on :8199 (keep it running)
python3 drills/load/issuer.py --tokens 1000 --out /tmp/tokens.json &

# 2. The backend on a throwaway database, trusting that issuer. All load comes from one address and few users,
#    so raise the rate limits for the run.
java -jar backend/build/libs/escrow-backend-*.jar \
  --spring.datasource.url=jdbc:postgresql://localhost:5432/escrow_load \
  --spring.datasource.username=… --spring.datasource.password=… \
  --identity.issuer-uri=http://localhost:8199 \
  --api.rate-limits.per-user-per-minute=1000000 --api.rate-limits.per-address-per-minute=100000000

# 3. The load (warm up at RATE=200 for 30s first)
docker run --rm --network host -v "$PWD/drills/load:/scripts:ro" -v /tmp/tokens.json:/data/tokens.json:ro \
  -e TOKENS=/data/tokens.json -e RATE=2000 -e DEALS=20 -e DURATION=5m grafana/k6:2.3.0 run /scripts/core-api.js
```

Run it from a separate machine against staging-sized hardware. Numbers from a laptop or a CI runner, where k6, the
backend and Postgres share the same cores, say whether the harness works, not whether the targets are met.

## Last results

| Date | Drill | Where | Result |
|---|---|---|---|
| 2026-10-20 | Worker kill mid-payout | Dev container, Testcontainers | ✅ killed with 1 in flight, 3 paid; 29 paid once, 1 `UNKNOWN`, `verify.sql` clean |
| 2026-10-20 | Restore (logical) | Dev container, Testcontainers | ✅ restored copy clean and identical; tampering reported as `audit_hash_mismatch`, `unbalanced_transaction` |
| 2026-10-20 | Load, 200 + 20 writes/s | Dev container, 4 shared cores, all on one box | ✅ read p99 61 ms, write p99 205 ms, 0 failures |
| 2026-10-20 | Load, 1,000 + 40 writes/s | same | ✅ once (read p99 75 ms, write p99 107 ms, 1,040 req/s); later runs on the same box failed at 570–740 req/s, the box shared with other work |
| 2026-10-20 | Load, 2,000 + 80 writes/s | same | ❌ the box saturates at ~1,100 req/s (p99 2.4–4 s). Not a verdict on the target: run on staging hardware |
| 2026-10-20 | Primary failover | Dev container, Testcontainers | ✅ primary killed with 5 paid, none lost; 2 s from the kill to the first payout on the new primary; 40 paid once each, `verify.sql` clean |
| 2026-10-20 | Point-in-time recovery | Dev container, Testcontainers | ✅ restored to the noted moment: the 10 escrows before it, none of the 10 after, `verify.sql` clean |
| 2026-10-26 | Primary failover | Staging server | ✅ `db-failover`: promoted in 1.5 s, backend on the new primary 0.2 s later; the last commit before it kept; a deploy-style `compose up` left the old primary fenced |
| 2026-10-26 | Rebuild of the pair | Staging server | ✅ `db-rebuild`: 28 s with the backend down; everything written while failed over kept; standby streaming, synchronous again |
| 2026-10-26 | Point-in-time recovery | Staging server | ✅ the README's restore of a `pg-backup` backup plus the WAL archive: 3 s, exactly what existed at the target and nothing after, `verify.sql` clean |

The load runs found two problems, fixed with them:
- Every authenticated request tried to insert its user (`INSERT … ON CONFLICT DO NOTHING`) before reading it: a
  write on every read. Known users are now one indexed read; only a first sight writes.
- `GET /v1/escrows` found a customer's escrows by `agreements.buyer_id` / `seller_id`, which had no index: every call
  read the whole table, so throughput fell as agreements grew. V21 adds both indexes (a BitmapOr, 0.4 ms at 8,436
  agreements).
