# Operator console

The back-office for operators (roadmap 4.5): React, [Refine](https://refine.dev) and Ant Design on admin-api. Its types
come from `api/openapi/admin-api.yaml` (`npm run generate`), so a console that drifts from the spec fails to typecheck.

| Page | What the operator does |
|---|---|
| UNKNOWN payouts | Mark a payout paid (with the Telebirr transaction ID) or not paid, with evidence. Needs a second operator. |
| Deposit review, Disputes | Open the escrow. Resolve a dispute (release or refund, second operator) or reject a deposit (one operator). |
| Unallocated receipts | Allocate a receipt to the escrow it was meant for. Needs a second operator. |
| Escrow | Parties, destinations, deposit claims, payouts, history and ledger, read-only. |
| Approvals | Approve or reject another operator's request. Your own requests can only be cancelled. |
| Controls | Kill switch: make a flag safe at once, and lower a limit at once. Moving a flag back and raising a limit are requests. |
| Alerts, Devices | Acknowledge alerts; payment-phone health; issue a one-time code to enrol a payment phone. |
| Verify.ET lookup | A Telebirr transaction's receipt next to what our ledger recorded. Uses a Verify.ET credit. |

admin-api enforces every rule here (MFA, maker-checker, states). The console only avoids offering what would be refused.

## Run it locally

Needs Node 22, the local stack (`infra/docker-compose.yml`, Keycloak on 8180) and the backend on 8080 with the `local`
profile, which runs both roles and turns Cloudflare Access off.

```sh
npm ci
npm run dev      # http://localhost:5173, /admin/v1 proxied to localhost:8080 (ADMIN_API to change)
npm test
npm run build    # dist/
```

Sign in as an operator with a second factor (docs/IDENTITY.md). Approving needs a second operator account.

## Configuration

Build-time, as `VITE_*` environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `VITE_OIDC_AUTHORITY` | `http://localhost:8180/realms/escrow` | The Keycloak realm |
| `VITE_OIDC_CLIENT_ID` | `escrow-backoffice` | Public client, code flow with PKCE |
| `VITE_API_BASE` | empty (same origin) | Where admin-api is |

## Deploying

Serve `dist/` from the admin host, with `/admin/v1/*` proxied to the `admin-api` deployable and every other path
falling back to `index.html`. Put the whole host behind Cloudflare Access: Access adds `Cf-Access-Jwt-Assertion` to
every request it lets through, which admin-api requires. Same origin, so no CORS. In the realm, add the host's
`https://…/callback` to the `escrow-backoffice` client's redirect URIs and its origin to web origins.

Tokens are kept in `sessionStorage`; closing the tab signs the operator out of the console.
