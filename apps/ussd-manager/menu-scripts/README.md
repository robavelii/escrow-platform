# Menu scripts

The Telebirr `*127#` menu, as data. The app's `UssdCommandExecutor` walks a script screen by screen. A Telebirr menu change needs a **new script version**, not a new app release.

| File | What it is |
|---|---|
| `telebirr.json` | The script. Each command type has a flow: the screens to expect in order and what to answer on each. |
| `telebirr.recordings.json` | The screens recorded from the real menu, with recipient, name and amount as placeholders. `UssdCommandExecutorTest` replays them against the script. |

## The format (schema 1)

```json
{ "schema": 1, "operator": "telebirr", "version": 1, "code": "*127#",
  "values":   { "comment": "Escrow payout" },
  "failures": ["(?i)insufficient", "..."],
  "flows": { "PAYOUT": [ { "expect": "<regex>", "choose" | "send" | "final": ..., "check": [...] }, ... ] } }
```

Each step matches the screen text with `expect`. Before matching, line endings are normalised, each line is trimmed and blank lines are dropped. The step then does exactly one of three things:

| Action | Does |
|---|---|
| `"choose": "<label regex>"` | Picks the **one** numbered option whose label matches. It never uses a fixed number, so added or renumbered items need no change. If none or several options match, the session is cancelled. |
| `"send": "recipient" \| "amount" \| "pin" \| "<name in values>"` | Types the value and presses Send. `pin` comes from the PIN vault only at that step. |
| `"final": true` | The closing screen ("your request is being processed"): it is read, then OK is pressed. **It is not proof**: the payout counts as SUCCEEDED only once the debit SMS for that amount and recipient arrives. |

`"check": ["recipient", "amount"]` compares named groups from `expect` with what was typed, before the PIN. Any difference cancels the session. The parser refuses a script that:
- checks anything after the PIN
- enters the PIN more than once
- puts anything but the closing screen after the PIN
- uses an unknown field
- has a schema other than the one the app reads

## Safety rules the executor enforces

- **Before the PIN:**
  - An unexpected screen, or a confirmation that differs from the command, cancels the session.
  - That's `FAILED`: nothing was or can be sent.
  - A screen matching a `failures` pattern gets a clearer reason ("refused by the operator").
- **After the PIN step begins:** anything unexpected, or no screen at all, is `UNKNOWN`. It is never retried.
- **The transcript sent as evidence** replaces the typed number and the recipient's name with `<recipient>` and `<name>`. The PIN is never on a screen.

## When Telebirr changes the menu

A changed screen makes payouts fail safely, before the PIN, with "unexpected screen at step N". To update:

1. **Re-record** the affected path with `scripts/ussd-recorder.py`. It enters menu numbers only, never a PIN or an amount. For the screens after the number prompt, do one supervised low-value transfer to your own second wallet.
2. **Update** `telebirr.recordings.json` with the new screens. Redact names, numbers and balances into `{recipient}`, `{name}` and `{amount}`.
3. **Edit** `telebirr.json` and bump `version`. If the change needs something schema 1 can't express, the format gets a new `schema` and the app a new release.
4. **Test:** run `./gradlew testDebugUnitTest`. The tests replay the recordings through the script.
5. **Publish** the script signed by the backend's command key. Phones accept only a signed script with a higher version, and each PAYOUT command names the script version it expects (`menuScript`).

### Dry run on a test phone

The `adbTest` build bundles this folder and walks a flow over adb up to the PIN prompt, then cancels:

```bash
adb shell am broadcast -a et.escrow.ussdmanager.adbtest.USSD_DRY_RUN \
    -n et.escrow.ussdmanager.adbtest/et.escrow.ussdmanager.ussd.UssdDryRunReceiver \
    --es flow PAYOUT --es recipient 09XXXXXXXX --es amount 1
```
