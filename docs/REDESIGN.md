# Redesign: customer app and operator console

Mockups: https://claude.ai/artifact/3uQ18M8qVpPJyztUmeTwZd (6 phone screens, 4 console pages).

## What is wrong today

| | Customer app | Operator console |
|---|---|---|
| Identity | No profile; nothing says who is signed in | Operators shown as `user:<uuid>`; no name or role in view |
| Finding a deal | The deal id only exists in the URL | IDs cut to 8 characters, which repeat for deals made in the same ~65 s (UUIDv7); no escrow list or search |
| Knowing what to do | No "your turn", no next step, no deadlines | Lands on *UNKNOWN payouts*; no overview of what needs attention or whether payouts can run |
| Money | Paying instructions easy to get wrong; no copy buttons; rejected claims say only "Rejected" | Payout provider not shown, so a simulated payout looks real; approvals show raw JSON |
| Updates | The page never refreshes itself | Queues show no counts |
| Mobile | Works on a phone but feels like a form; installable only by browser menu | Not a goal: desktop first, usable on a tablet |

## Look (both apps)

One small system, shared by both: the existing Escrow green `#0B6E4F` as the only brand color, a cool neutral ground `#F4F6F5`, amber `#A2470A` on `#FDF0E1` for "needs action", blue `#1E56C8` on `#E6EEFC` for "waiting / information", red only for destructive actions. Noto Sans plus Noto Sans Ethiopic: the app keeps system fonts (both ship with Android), so nothing is downloaded. Every text color passes 4.5:1, touch targets are at least 44 px, states are never told apart by color alone.

## Customer app (`apps/web`)

Phone first, installable, English and Amharic for every new string.

**C1. Shell and profile**
- Top bar with the signed-in identity; bottom navigation: Deals, New offer, Join, Profile.
- Profile page: name, number, language, notifications, install, help, sign out.
- Shared components: card, status chip, progress stepper, copy field, countdown, banner, segmented control.
- Backend: `GET /v1/me` adds the phone number and an optional display name; `PATCH /v1/me` sets the name.

**C2. Deal reference and deal page**
- Short unique reference per escrow (`ESC-XXXX-XXXX`, random, unique index, backfilled), with a copy button and "quote this to support".
- Progress stepper (Agreed → Paid → Delivered → Released, with dispute and refund branches).
- "Your turn" or "Waiting for…" banner: one sentence per role and state.
- Deadlines with date and time: pay by, deliver by, inspection ends, automatic release.
- "What happened" timeline; terms folded away; the other party as name and masked number.
- The page refreshes itself every 10–15 s while waiting on payment, payout or the other party.
- Backend: `reference`, `fundingDeadline`, `inspectionEndsAt`, `autoReleaseAt`, `counterparty {displayName, maskedPhone}` on the escrow.

**C3. Paying**
- Numbered Telebirr steps; copy buttons for the number and the exact amount; countdown.
- "Exact amount, from this number only" stated where it is needed, with what happens otherwise (held for review, never lost).
- Claim results in plain words from the API's `decision` (`amount_mismatch` → "You sent X, the deal needs Y").
- "Paid but not showing after 5 minutes?" with the reference.

**C4. Home, new offer, invite**
- Home grouped into *Your turn*, *Waiting on others*, *Finished*; each card shows the reference, a 4-step progress bar and the next deadline.
- New offer: selling/buying switch, live "you receive" preview, date and inspection chips, Telebirr number filled from sign-in.
- Invite: one Share button, plus a link (`/join/?code=…`) that opens Join with the code filled in; "what happens next".
- Open offers get *Share the invite again*. If the backend keeps only a hash of the code, this becomes *Withdraw and make a new invite*.

**C5. Installable app**
- The manifest and service worker already exist. Add: an in-app install prompt (`beforeinstallprompt` on Android, short instructions on iPhone), a correctly padded maskable icon, app shortcuts (New offer, Join), an offline page, and a versioned shell cache.
- Deal notifications by Web Push (free, unlike SMS): paid, delivered, released, dispute. Needs VAPID keys and a push-subscription table on the backend. iPhone delivers them only to an installed app (iOS 16.4+).
- Sign-in page explains escrow in three steps before asking for the number.

## Operator console (`apps/backoffice`)

Keep Refine and Ant Design; theme them with the tokens above.

**K1. Frame**
- Header: operator name, role and "2-step verified"; a STAGING/PRODUCTION badge; a global search box.
- Sidebar grouped as *Today*, *Work queues* (with live counts), *Records* (Escrows, Approvals, Audit log), *Operations* (Payment phones, Wallets, Controls and limits, Alerts, Verify.ET).
- Backend: an operator directory, so every `user:<uuid>` is shown as a username (operators) or a masked number (customers).

**K2. Today (the landing page)**
- Health: payouts paused or running and through which provider (simulator called out); the payment phone (online, ticket, assigned wallet); each wallet's balance and last reconciliation; today's payouts against the daily limit.
- *Needs you*: approvals waiting for this operator, queue items and open alerts, each with its action.
- Latest activity.
- Backend: `GET /admin/v1/overview`.

**K3. Escrows**
- List and search by reference, full id, any party's number or a Telebirr transaction id, with state filters.
- Escrow page: people, money, deadlines, every money movement with its provider and reference (a simulated payout is flagged), activity with names, and only the actions the state allows.
- Every escrow-id field (Allocate and the rest) accepts the reference.
- Backend: `GET /admin/v1/escrows?q=&state=`; the escrow detail adds payment intents and the reference.

**K4. Approvals in plain words**
- One sentence per action ("Make Payment phone pixel pay out from wallet main"), a now/after comparison, and context (the phone's health, the escrow, the receipt).
- Tabs: *Waiting for you*, *Requested by you* (withdraw), *History*. Your own requests are never offered for approval.

**K5. Operations**
- Payment phones: health and the assign action (#86).
- Wallets: balance, reconciliation history, surplus or shortfall explained, and what pauses payouts.
- Controls: each flag and limit explained in one line.
- Alerts with acknowledge.
- Unallocated receipts suggest the escrows they could belong to.

## Order

1. **C2's reference and K3's search first**: they remove today's biggest friction (allocating a receipt).
2. C1 and K1 (frames), then C3 and K2.
3. C4, K4, K5.
4. C5 (install and push).

Every item is its own PR, with tests and Amharic strings.

## Decisions needed

1. Reference format: `ESC-XXXX-XXXX`, or shorter?
2. Show each party the other's name (if set) and masked number?
3. Web Push for deal notifications instead of SMS?
