# Telebirr SMS fixtures

These are parser fixtures for ROADMAP item 3.3 (Telebirr SMS ingest and parser). Item 3.5 (device gateway deposit matcher) uses them too. They are redacted from real Telebirr SMS received between 2021 and 2026 on the owner's test phone.

## Redaction

Every personal value is replaced with a synthetic value of the same shape:

- Names, phone numbers, account numbers, transaction IDs, receipt links, lottery IDs, merchant names, amounts and balances are all replaced.
- Phone numbers keep their country code, their `2519` mobile prefix and their `****` mask.
- Transaction IDs keep their length, their character classes and the first two characters.
- Amounts keep their digit count and their thousands-separator style.
- One value is replaced consistently within a message, so the transaction ID in the text and in the receipt link stay equal.

These values are kept as they were:

- Fees and VAT, because they are public tariffs.
- Dates and times.
- Bank names, because they are public institutions and the parser must see every variant.

Verification-code (OTP) SMS were excluded entirely.

Amounts and balances are random. They are not arithmetically consistent across messages; for example, the balance after a credit is not the previous balance plus the amount.

## Format

`fixtures.json` is an array of objects:

| Field | Meaning |
|---|---|
| `id` | `<category>_<nn>` |
| `category` | Message type (see below) |
| `kind` | `credit`, `debit`, `balance` or `ignore`. The parser must produce no event for `ignore`. |
| `sender` | SMS sender ID |
| `received_at` | When the phone received the SMS (EAT) |
| `body` | Exact SMS body, including the original line breaks and doubled spaces |
| `expected` | Fields the parser must extract. Amounts are plain decimal strings with no thousands separator. `occurred_at` is the time in the body, as ISO 8601 with `+03:00`. |

`expected` keys: `amount`, `balance` (the e-money account balance), `other_balance` (savings, incentive or bonus balance, never the wallet), `transaction_id`, `counterparty_name`, `counterparty_phone`, `service_fee`, `vat`, `occurred_at`. A key is present only when the message carries it.

| Kind | Categories |
|---|---|
| credit | `credit_p2p`, `credit_bank` (bank → Telebirr), `credit_generic` ("account has been credited") |
| debit | `debit_p2p`, `debit_bank` (Telebirr → bank), `debit_merchant`, `debit_airtime` |
| balance | `balance_query`, `savings` (moves between the wallet and a savings account), `reversal` (no amount; only a balance) |
| ignore | `credit_airtime`, `pin_error`, `bonus`, `other` (lottery, promotions, Amharic marketing) |

## What the source data showed

These findings come from 2,904 messages from sender `127` and sender `telebirr`.

- **Sender ID.** Every transaction SMS comes from `127`. The `telebirr` sender only sends promotions. The receiver should accept `127` only. A sender ID can be spoofed, so a balance delta must still confirm every SMS (DEVICE_GATEWAY_PLAN).
- **Transaction ID.** It is always 10 characters, `[A-Z0-9]{10}`. 11 of 1,977 IDs arrived in more than one SMS, so deduplicate by transaction ID.
- **Balance.** Every transaction SMS (1,985 of 1,985) includes the resulting balance. Dedicated balance SMS are rare: they are the answer to a `*127#` balance query (its screen only says the request is being processed), and list the e-money balance first or the incentive balance first.
- **Counterparty phone.** Since early 2025 it is masked as `2519****1234`. Before that it was the full number, sometimes with a leading space: `( 251912345678)`. Matching a payer therefore relies on the last four digits plus the name. Some incoming transfers carry an unexplained six-digit number after the phone.
- **Dates.** Transfers use `dd/mm/yyyy HH:mm:ss` and bank credits use `yyyy-mm-dd HH:mm:ss`, both in EAT. The SMS arrives 0–3 minutes after the time in the body. One savings SMS from Telebirr carries the year `2611` (`savings_03`), so check the body time against `received_at` and never trust it alone.
- **Wording drifts over time.** The service-fee clause changed three times between 2024 and 2025: no VAT, "(including 15% VAT)", then "and 15% VAT on the service fee is". "E-money" and "E-Money" both occur. Whitespace is irregular: doubled spaces, a line break inside "transaction number is\nXXXX", and a trailing space after the name. Anchor the parser on phrases, not on fixed positions.
- **The greeting is not a stable field.** It may be "Dear <first name>", "Dear <full name>", "Dear Customer", "Dear " with nothing after it, or "Dear <phone> - <full name>".
- **Savings messages carry two balances.** Only the e-money or "telebirr Account" balance is the wallet.
