# Customer web app

Buyers and sellers on their phones (roadmap 4.6): a Next.js app exported as static files, installable as a PWA, in
Amharic and English. It calls core-api on its own origin; its types come from `api/openapi/core-api.yaml`
(`npm run generate`), so an app that drifts from the spec fails to typecheck.

| Screen | What the customer does |
|---|---|
| Home | Their escrows and open offers |
| New deal | Propose the terms as buyer or seller and get a one-time invite code to share |
| Join | Enter the code and their Telebirr number: the escrow is created |
| Escrow | Accept, cancel, pay, mark delivered, confirm and release, or report a problem, as the escrow's state allows |

**Paying.** Two routes, never mixed, because the backend matches them differently:

- From the buyer's own Telebirr number: the escrow's unique amount (a few centimes under the deposit). The payment
  phone confirms it by itself; nothing to paste.
- From any other number: exactly the deposit, then paste the Telebirr SMS or the transaction number. The reference is
  extracted on the phone (`src/lib/reference.ts`, the backend's rule) and only the reference is sent, never the SMS.

**Sign-in.** Keycloak, code flow with PKCE, client `escrow-web`, tokens in `sessionStorage`. How customers prove who
they are (phone OTP, roadmap 4.1 part 2) is configured in Keycloak; this app does not change for it. Until then
customer accounts exist only if an admin creates them: self-registration is off.

**Amharic.** `src/i18n/messages.ts` holds every string. The Amharic must be reviewed by a native speaker before real
customers see it.

## Run it locally

Needs Node 22, the local stack (`infra/docker-compose.yml`, Keycloak on 8180) and the backend on 8080.

```sh
npm ci
npm run dev      # http://localhost:3000, /v1 proxied to localhost:8080 (CORE_API to change)
npm test
npm run build    # out/: static files
```

## Configuration

Build-time `NEXT_PUBLIC_*` variables: `NEXT_PUBLIC_OIDC_AUTHORITY` (default the local realm),
`NEXT_PUBLIC_OIDC_CLIENT_ID` (`escrow-web`), `NEXT_PUBLIC_API_BASE` (empty: same origin).

## Deploying

Serve `out/` from the customer host with `/v1/*` proxied to the `api` deployable; every route is a directory with an
`index.html`. Add the host's `https://…/callback/` to the `escrow-web` client's redirect URIs and its origin to web
origins. `sw.js` caches the app shell for bad connections and never caches `/v1`.
