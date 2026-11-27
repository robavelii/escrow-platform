# Identity and access (roadmap 4.1)

Keycloak issues the tokens. The backend is an OAuth2 resource server: it holds no passwords and keeps no sessions, and it trusts only tokens that Keycloak signed for the `escrow-api` audience.

## The realm

`infra/keycloak/escrow-realm.json` is the source of truth. The local stack (`infra/docker-compose.yml`) and the `KeycloakLoginTest` both import it.

| Item | Setting |
|---|---|
| Roles | `customer` (core-api), `operator` (admin-api) |
| `escrow-web` | Public client with PKCE (S256). Serves the customer web app and the Telegram Mini App. Its tokens carry only the `customer` role (scope mapping). Sign-in uses the **customer phone** flow: Telegram launch data inside the Mini App, a phone number and SMS code anywhere else (below). |
| `escrow-backoffice` | Public client with PKCE. Its tokens carry only the `operator` role. Sign-in uses the **operator browser** flow: password, then a refusal for anyone without the `operator` role, then a TOTP code **every time**. An operator with no OTP device sets one up at first login. |
| `escrow-api` | Audience only. Every app token has `aud: escrow-api`. |
| Token claims | `realm_access.roles`, `azp` (the app), `amr` (`["pwd","otp"]` after the operator flow; `["sms"]` or `["telegram"]` after the customer one); customers signed in by phone also `phone_number` (E.164) and `phone_number_verified`, those signed in by Telegram `telegram_id` and `name` |
| Policies | Access tokens last 5 minutes. Refresh tokens rotate (single use). Brute-force lockout is on. No self-registration with a password: a customer account is created only by a verified phone or Telegram sign-in. |
| Languages | English and Amharic; the web app passes its language (`ui_locales`) |

## What the API requires

| Routes | Token |
|---|---|
| `/v1/**` (core-api) | Role `customer`, issued to a customer client (`identity.customer-clients`, default `escrow-web`) |
| `/admin/v1/**` (admin-api) | A valid Cloudflare Access assertion first (`Cf-Access-Jwt-Assertion`), then role `operator`, issued to `escrow-backoffice`, with a second factor in `amr` (`otp`, `hwk` or `swk`) |
| `/device/**` | No token. Devices sign every request (DEVICE_API.md). |
| `/actuator/health`, `/actuator/info` | Open |
| Anything else | Closed |

Every token's signature, issuer, lifetime and audience are checked.

- **Refusals** are RFC 9457 problems:
  - `unauthenticated` (401, with `WWW-Authenticate: Bearer`)
  - `forbidden` (403)
  - `mfa-required` (401, `error="insufficient_user_authentication"` per RFC 9470, so the back-office knows to sign in again with the second factor)
- **Users.** The first valid token for a person creates their user (`users`, keyed by issuer and subject). Their id never changes. Controllers take a `CurrentUser` parameter, whose `actor` (`user:{id}`) is what the audit trail and approvals record.

## Configuration

| Setting | Default | Meaning |
|---|---|---|
| `IDENTITY_ISSUER_URI` | none | The realm URL, e.g. `http://localhost:8180/realms/escrow`. **Without it, every token is refused.** |
| `identity.audience` | `escrow-api` | |
| `identity.customer-clients` | `escrow-web` | Comma-separated |
| `identity.operator-clients` | `escrow-backoffice` | |
| `identity.mfa-methods` | `otp,hwk,swk` | `amr` values that count as a second factor |

The realm's redirect URIs are `localhost` only. Each environment sets its real app URLs in Keycloak.

## Customer phone sign-in

Customers sign in with an Ethiopian mobile number (`09…` or `07…`, any way they type it) and a one-time code sent by SMS through AfroMessage. It is a Keycloak provider, `identity/keycloak-phone-otp` (`escrow-phone-otp.jar` in `/opt/keycloak/providers`), used by the realm's **customer phone** flow, which `escrow-web` signs in with. The backend and the web app know nothing of it: they see a token.

1. The customer enters their number. A 6-digit code goes to it by SMS, in their language.
2. They enter the code. A right code within 5 minutes signs them in; at the first one, their account is created: the `customer` role, username `2519…`, `phone_number` `+2519…`, `phone_number_verified` `true`. A number nobody has verified never becomes an account.

| Limit | Default | SPI option (`--spi-authenticator--phone-otp--…`) |
|---|---|---|
| Code length | 6 digits | `code-length` |
| Code lifetime | 5 minutes | `code-ttl` (seconds) |
| Wrong codes before starting again | 5 | `max-attempts` |
| Codes per sign-in | 3 | `max-sends-per-login` |
| Codes per number | 5 an hour, 60 s apart | `max-sends-per-hour`, `resend-after` (seconds) |
| Role of a new account | `customer` | `new-user-role` |

Only a salted SHA-256 of a code is kept, in the authentication session. No code or message text is logged; numbers are logged masked (`+2519******44`). The per-number limits are in memory, so they hold per Keycloak node and reset on a restart. With more than one node, put them in a shared store first.

| Environment variable (Keycloak) | |
|---|---|
| `AFROMESSAGE_API_KEY` | The AfroMessage token. Without it Keycloak starts, but every attempt says the code could not be sent. |
| `AFROMESSAGE_SENDER`, `AFROMESSAGE_IDENTIFIER_ID` | Optional: an approved sender name and its identifier; the account's defaults otherwise. |
| `PHONE_OTP_SMS_SENDER` | `afromessage` (default), or `log` for local development only: codes go to the Keycloak log, nothing is sent. |
| `AFROMESSAGE_BASE_URL` | `https://api.afromessage.com/api/`. Tests point it at a fake. |

Build the provider with `cd backend && ./gradlew :keycloak-phone-otp:jar`; `KeycloakLoginTest` runs the realm with it and a fake AfroMessage. The Amharic texts (`theme-resources/messages/messages_am.properties`) are a draft for review.

## Telegram sign-in

Inside the Telegram Mini App, customers sign in with their Telegram account alone: no phone number, no code. It is the `telegram-mini-app` authenticator in the same provider jar, first in the **customer phone** flow as an alternative to the phone sign-in.

1. The web app, opened in Telegram, starts the usual authorization request with one more parameter: `tg_init_data`, the Mini App's launch data (`Telegram.WebApp.initData`). Keycloak keeps unknown authorization parameters as client notes; the authenticator reads it from there, once.
2. Without it (any browser outside Telegram) the step is skipped and the phone sign-in runs.
3. With it, the data must carry a valid hash for **this bot's token** (Telegram's documented HMAC-SHA256 check) and an `auth_date` no older than 10 minutes, and must not have signed in before: each launch data signs in **once** (its hash is kept in Keycloak's single-use store). Anything else ends on an error page; it never falls through to the phone form.
4. The customer is the account whose `telegram_id` attribute matches, created at the first sign-in: role `customer`, username `tg-<id>`, first and last name as on Telegram (refreshed at each sign-in), `telegram_username` if they have one.

A Telegram account has no phone number in Escrow, and needs none: each side gives its Telebirr number when it claims or creates an escrow. A person who signs in by phone on the web and by Telegram in the Mini App has two separate accounts.

| Setting (Keycloak) | |
|---|---|
| `TELEGRAM_BOT_TOKEN` | The bot's token from @BotFather. Without it Keycloak starts, the phone sign-in works, and Telegram sign-in is refused with "not available right now". Anyone with the token can sign in as any Telegram user: keep it as secret as the database password. |
| `--spi-authenticator--telegram-mini-app--max-age` | Seconds the launch data stays usable after the Mini App opened (default 600). After that, or after signing out, the person closes and reopens the Mini App. |

Launch data travels in the authorization URL, which proxies may log (staging's Caddy does). That is why it is single-use and short-lived: a copy is worthless once it has signed in, or after 10 minutes. The authenticator itself logs only why data was refused and the Telegram id it signed in.

A link to the authorization endpoint with someone else's launch data (login CSRF) gets nowhere: the customer flow has no cookie step, so Keycloak never reuses that session silently, and the web app rejects a callback it did not start (no matching `state`).

## Not yet

- **WebAuthn for operators.** The realm has the required action, but the operator flow asks for TOTP only.

## Deployables and Cloudflare Access

The same jar runs as either deployable. `app.roles` says which routes it serves:

| `app.roles` | Serves |
|---|---|
| `api,admin-api` (default) | Both. For local development and the single-host prototype. |
| `api` | `/v1/**`. `/admin/v1/**` answers 404. |
| `admin-api` | `/admin/v1/**`. `/v1/**` answers 404. |

Device routes and health are served by every deployable.

Every `/admin/v1/**` request must carry a valid Cloudflare Access token in `Cf-Access-Jwt-Assertion`. It is checked before the operator token, and a request without one gets `access-required` (403).

| Setting | Default | Meaning |
|---|---|---|
| `admin.cloudflare-access.team-domain` | none | e.g. `escrow.cloudflareaccess.com`. Keys come from `https://{team-domain}/cdn-cgi/access/certs`. |
| `admin.cloudflare-access.audience` | none | The Access application's audience (AUD) tag |
| `admin.cloudflare-access.required` | `true` | `false` only in the `local` profile. **Without a team domain and audience, every admin request is refused.** |
