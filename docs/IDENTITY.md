# Identity and access (roadmap 4.1)

Keycloak issues the tokens. The backend is an OAuth2 resource server: it holds no passwords and keeps no sessions, and it trusts only tokens that Keycloak signed for the `escrow-api` audience.

## The realm

`infra/keycloak/escrow-realm.json` is the source of truth. The local stack (`infra/docker-compose.yml`) and the `KeycloakLoginTest` both import it.

| Item | Setting |
|---|---|
| Roles | `customer` (core-api), `operator` (admin-api) |
| `escrow-web` | Public client with PKCE (S256). Serves the customer web app and the Telegram Mini App. Its tokens carry only the `customer` role (scope mapping). |
| `escrow-backoffice` | Public client with PKCE. Its tokens carry only the `operator` role. Sign-in uses the **operator browser** flow: password, then a refusal for anyone without the `operator` role, then a TOTP code **every time**. An operator with no OTP device sets one up at first login. |
| `escrow-api` | Audience only. Every app token has `aud: escrow-api`. |
| Token claims | `realm_access.roles`, `azp` (the app), `amr` (`["pwd","otp"]` after the operator flow) |
| Policies | Access tokens last 5 minutes. Refresh tokens rotate (single use). Brute-force lockout is on. No self-registration. |

## What the API requires

| Routes | Token |
|---|---|
| `/v1/**` (core-api) | Role `customer`, issued to a customer client (`identity.customer-clients`, default `escrow-web`) |
| `/admin/v1/**` (admin-api) | Role `operator`, issued to `escrow-backoffice`, with a second factor in `amr` (`otp`, `hwk` or `swk`) |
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

## Not yet (4.1 part 2)

- **Customer phone OTP.** Customers will sign in with their phone number and a one-time SMS code (and through Telegram). This needs an SMS provider, which is an owner decision. Until then the web client uses Keycloak's standard login.
- **WebAuthn for operators.** The realm has the required action, but the operator flow asks for TOTP only.
