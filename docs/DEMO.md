# Demo script

The escrow end to end with real Telebirr money through the payment phone (DEVICE_GATEWAY_PLAN), including the
airplane-mode safety demo. About 20 minutes. Rehearse it on staging before showing it to anyone.

## Before the demo

The day before:

- [ ] Staging is up: backend with the device gateway on, Keycloak, the customer web app and the operator console
      (roadmap 5.1), each reachable from the demo phones.
- [ ] The payment phone is enrolled, **ACTIVE** and assigned to the escrow wallet (console → Devices), attested within
      the last hour, its last poll under a minute ago. Charged, on Wi-Fi *and* mobile data, approve-on-device off.
- [ ] A **spare wallet and SIM** are ready: Telebirr may freeze a wallet that looks commercial (DEVICE_GATEWAY_PLAN §1).
- [ ] Two customer accounts (buyer and seller) on two phones with Telebirr, each holding a little more than the deal.
- [ ] Two operator accounts with their second factor, signed in to the console on two laptops.
- [ ] For the safety demo, the backend runs with `payments.device-gateway.result-deadline=PT2M` (default 30 minutes),
      so a silent payout turns UNKNOWN while the audience watches.
- [ ] `drills/verify.sql` on staging returns nothing. The console shows no open alerts and empty queues.
- [ ] Use a small amount (e.g. 50 ETB). Real money moves.

On the screens: the buyer's phone, the seller's phone, the console, and the payment phone (camera or screen mirror),
so the audience can see the USSD session run by itself.

## The script

1. **A deal.** The seller opens the web app, *New deal*: they are the seller, 50 ETB, fee paid by the seller, today's
   date plus three days. Share the invite code with the buyer.
   *Point out:* the terms are fixed once both accept; nobody can change where the money goes.

2. **The buyer joins and accepts.** *Join with a code*, their Telebirr number, *Accept the terms*. The escrow waits for
   the buyer's payment and shows how to pay: a unique amount a few centimes under 50 ETB, from the buyer's own number.

3. **Paying.** The buyer sends exactly that amount with Telebirr to the escrow number. Within about a minute the
   payment phone receives the credit SMS, checks the balance, and the escrow turns **Paid. Waiting for delivery** on
   both phones.
   *Point out:* an SMS alone funds nothing (anyone can fake one); the phone's balance has to rise by that amount. The
   unique amount says whose payment it is.

4. **Delivery and release.** The seller taps *I delivered the item*; the buyer taps *I received it. Release the money*
   and confirms. The payment phone wakes up and runs the Telebirr menu by itself; the seller's phone receives the money
   and the Telebirr receipt. The escrow shows **Done. The seller was paid**.
   *Point out:* in the console, the escrow's ledger: every birr in and out, always balanced; its history, every step
   with who did it.

5. **A dispute and a refund.** Run steps 1–3 again with a second deal. The buyer taps *There is a problem* and writes
   what went wrong. In the console (Disputes), operator A opens it and *Resolve dispute* → refund the buyer. Operator A
   cannot approve their own request; operator B approves it on the Approvals page. The phone pays the buyer back.
   *Point out:* no single operator can move money.

6. **The safety demo.** Run steps 1–4 with a third deal, and the moment the payment phone starts the USSD session,
   turn on **airplane mode**.
   - The payout stays in flight; after the result deadline the escrow shows as being paid and the console lists it under
     **UNKNOWN payouts**. *Point out:* the system does not know whether the money left, so it **sends nothing again**.
     Resending blindly is how payment systems pay twice.
   - Turn airplane mode off. If the transfer went through, the debit SMS reaches the phone, the backend matches it
     (amount, recipient, time) and the payout settles as paid by itself.
   - If it did not go through, the payout stays UNKNOWN. Operator A looks the wallet history up on the phone, marks it
     *Not paid* with that evidence, operator B approves, and the payout runs again, once.

7. **Kill switch.** In the console, *Make safe now* on `payouts_paused`: every payout stops at once. Resuming is a
   request a second operator approves.

## After the demo

- [ ] Every demo escrow is done: no UNKNOWN payouts, no open disputes, empty deposit review.
- [ ] `drills/verify.sql` returns nothing.
- [ ] The wallet balance on the phone equals what the console's reconciliation expects (no `WALLET_SHORTFALL` or
      `WALLET_SURPLUS` alert).
- [ ] Put `payments.device-gateway.result-deadline` back to its default.

## If something goes wrong on stage

| It | Do |
|---|---|
| The escrow does not turn Paid after the buyer pays | Check the payment phone is online. A credit is confirmed only with a balance check before and after it; the phone runs one after every SMS. If it was the wrong amount, it is in deposit review: allocate it (RUNBOOKS.md). |
| The USSD session stops halfway | That is the safety demo: it is UNKNOWN, nothing is resent. Settle it as in step 6. |
| The wallet is frozen | Switch to the spare wallet and SIM (ASSIGN_PAYOUT_DEVICE, second operator). |
| A `WALLET_SHORTFALL` alert, payouts paused | Stop the demo and follow RUNBOOKS.md. Never resume to finish a demo. |
