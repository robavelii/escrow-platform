# Operator runbooks

What an operator does for each queue and alert. Everything is done in the operator console (`apps/backoffice`), which
calls admin-api; nothing here is done in the database. Actions that move money need a **second operator** to approve
them (Approvals page); one operator can only make things safer. Every action is recorded in the audit trail.

The rules every runbook keeps:

- **Never pay twice.** A payout we lost track of is `UNKNOWN` until there is evidence. It is never retried blind.
- **No evidence, no decision.** Look up the Telebirr transaction (Verify.ET lookup page) or read the wallet's history
  on the payment phone before deciding.
- **When in doubt, pause.** *Make safe now* on `payouts_paused` stops every payout at once. Resuming is maker-checker.

## Queues

### UNKNOWN payouts

A payout was sent (or may have been) and we do not know the outcome: the provider timed out, the phone lost its
connection, or the phone's result never came. The escrow is `PAYOUT_UNKNOWN` (or `REFUND_UNKNOWN`) and stays there.

1. Open the payout's escrow and note the amount, destination and submission time.
2. Find the evidence:
   - **Device payouts:** the debit SMS on the payment phone, or the wallet's transaction history in the Telebirr app,
     around the submission time. A debit SMS that reaches the backend later settles the payout by itself; check the
     queue again first.
   - **Any payout with a transaction ID:** the Verify.ET lookup. It shows the receipt (amount, receiver) and whether our
     ledger has recorded it.
3. Decide:
   - **It was paid** (a matching debit with a transaction ID): *Paid* on the queue, with the transaction ID and the
     evidence. A second operator approves; the payout settles as succeeded and the escrow completes.
   - **It was not paid** (the wallet history for the whole window shows no matching debit): *Not paid*, with the
     evidence. A second operator approves; the escrow returns to pending and the payout is made again.
   - **Not sure:** leave it. An `UNKNOWN` payout costs only time.

### Deposit review

Money arrived that did not fit: the wrong amount, from an unexpected number, after the escrow stopped waiting, or a
transaction reference that needs a person. The escrow is `DEPOSIT_REVIEW`.

1. Open the escrow: the deposit claims tab shows what the buyer reported and why it went to review.
2. Look up the transaction (Verify.ET lookup) and check the unallocated receipts queue for the same transaction ID.
3. Decide:
   - **The money is the deposit** (or the escrow's unique device amount): on the unallocated receipts queue,
     *Allocate* it to this escrow. A second operator approves; the escrow is funded.
   - **It is not** (short, or the buyer wants out): *Reject deposit* on the escrow, with the reason. The escrow is
     cancelled; any money that arrived stays in the unallocated queue to be returned to the payer.

   - **The money arrived but there is no receipt** (the payment phone never recorded it, e.g. a reference the
     verifier could not confirm): *Record a receipt* on the unallocated receipts queue, with the transaction ID, the
     amount, the evidence (the wallet's Telebirr history, or the Verify.ET lookup showing it reached our wallet) and
     this escrow's ID. A second operator approves; the receipt is recorded and funds the escrow.


### Disputes

A party said something went wrong after the deposit. The escrow is `DISPUTED` and nothing moves until it is resolved.

1. Contact both parties; collect the agreement, delivery proof and photos. Follow the dispute SOP (gate G4).
2. On the escrow, *Resolve dispute*: release to the seller or refund the buyer, with the reasoning as the reason. A
   second operator approves; the payout then runs like any other.

### Unallocated receipts

Money in one of our wallets that funded nothing (alert `UNALLOCATED_RECEIPT`). Find the escrow it was meant for: the
amount, the sender's number and the time usually match a waiting escrow or one in deposit review. Then either:

- *Allocate* it to that escrow (second operator); or
- *Return* it to whoever paid it, when it funds nothing (the wrong amount, a cancelled deal). The credit SMS hides the
  sender's number, so take the number from the payer and check it against evidence: their Telebirr receipt for this
  transaction, or the wallet's history. A second operator approves, and the payment phone pays the whole amount back
  from the wallet it came into. Follow it on the Returns page.

### Returns

Unallocated receipts being paid back. A return that **failed** (alert `RECEIPT_RETURN_FAILED`, e.g. the number is not a
Telebirr account) is back among the unallocated receipts: check the number and decide again. One that is **UNKNOWN** is
settled like an UNKNOWN payout: *Paid* with the transaction ID, or *Not paid* with the wallet history; either needs a
second operator. Never send the money again by hand.

## Alerts

Acknowledge an alert only once its cause is handled, with a note saying what was done.

| Alert | Means | Do |
|---|---|---|
| `WALLET_SHORTFALL` (critical) | The wallet holds less than the ledger says. Payouts and verify-only funding were paused automatically. | Stop. Compare the phone's balance and history with the escrow's ledger (Escrow → Ledger) and the in-flight payouts. Find the missing money before anything else. Resume (`SET_FLAG`, second operator) only once the next reconciliation passes. |
| `WALLET_BALANCE_STALE` (critical) | No balance from the phone for 30 minutes. Paused automatically. | Check the phone (Devices): powered, online, polling. Once it reports a balance and reconciliation passes, resume with a second operator. |
| `WALLET_RECONCILIATION_FAILED` (critical) | Reconciliation could not run. Paused. | Engineering. |
| `WALLET_SURPLUS` (warning) | More money than the ledger knows, for over 2 hours. Usually an unrecorded deposit. | Check unallocated receipts and deposit review; find the credit in the wallet's history and *Record a receipt* for it. |
| `DEPOSIT_UNCORROBORATED` | A credit SMS no pair of balance checks confirmed in time. Nothing was recorded. | Check the phone's balance and Telebirr history. Spoofed: nothing to do. Real: the wallet now holds money the ledger lacks (a `WALLET_SURPLUS` follows). *Record a receipt* (unallocated receipts queue) with the transaction ID, amount and evidence, and the escrow's ID if it was a deposit; a second operator approves. |
| `CREDIT_WITHOUT_TRANSACTION` | A credit SMS without a transaction ID. | Read the SMS on the phone; treat as unallocated money. |
| `RECEIPT_RETURN_FAILED` | Returning an unallocated receipt failed; it is unallocated again. | Check the payer's number (Returns), then return or allocate it again. |
| `DEVICE_PAYOUT_UNVERIFIED`, `DEVICE_PAYOUT_CONTRADICTION`, `DEVICE_RESULT_CONFLICT`, `DEVICE_PAYOUT_AMBIGUOUS_SMS` | The phone's report of a payout does not match the evidence (Verify.ET, the debit SMS). | Treat the payout as UNKNOWN until the evidence agrees. If the phone may be compromised, pause payouts and quarantine it. |
| `DEVICE_PAYOUT_FEE_UNKNOWN`, `DEVICE_PAYOUT_FEE_OVER_RESERVE` | Telebirr's fee could not be read, or was more than reserved. | Read the debit SMS; tell engineering if the tariff changed. |

## Payment phones

- **Quarantined** (Devices page): the phone failed attestation or misbehaved. It receives no commands. Find out why
  before anything else; do not re-enrol it without engineering.
- **A command will never be reported** (the phone was lost or wiped mid-payout): its payout is UNKNOWN; settle it as
  above, then *ABANDON_DEVICE_COMMAND* (second operator) to free the wallet for another phone.
- **Moving a wallet to another phone:** *ASSIGN_PAYOUT_DEVICE* (second operator), only to an ACTIVE, attested phone.
- **Enrolling a phone:** on Devices, *Issue enrolment code*, and type the code into the phone's app within 30 minutes.
  It works once and only for you. Each operator holds at most three unused codes.

## The kill switch

- *Make safe now* on `payouts_paused` (Controls) stops every payout immediately. Use it for anything that looks like
  money moving wrongly; explain why in the reason.
- *Make safe now* on `verify_et_enabled` stops all Verify.ET calls (deposits by reference then queue for review).
- Lifting either is a *Request*, approved by a second operator after the cause is understood.
- *Lower now* on a limit (Controls) takes effect at once, by one operator: a lower limit only holds money back.
  Raising it again is a *Request*.

## After a crash, failover or restore

Run `drills/verify.sql` against the database (drills/README.md). An empty result means the ledger, audit trail and
payouts are consistent. Any row: pause payouts and call engineering before anything else.
