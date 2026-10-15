# API contracts

These specs are the source of truth for the three APIs (IMPLEMENTATION_PLAN §4.4). Code follows the spec, never the other way round.

| Spec | Routes | Auth |
|---|---|---|
| `core-api.yaml` | `/v1/**` | Customer token (docs/IDENTITY.md) |
| `admin-api.yaml` | `/admin/v1/**` | Operator token with a second factor |
| `device-api.yaml` | `/device/v1/**` | Signed device requests, plus an integrity ticket for commands (DEVICE_API.md) |

## Changing an API

1. Edit the spec. Then run the lint:

   ```
   npx @redocly/cli@2.55.0 lint --config api/openapi/redocly.yaml
   ```

2. Build the backend. `./gradlew build` turns each spec into Spring interfaces and DTOs under `et.escrow.api.contract.*`. The build is set up to fail on drift:
   - An operation without an implementation does not compile.
   - A controller method whose signature no longer matches the spec does not compile.
   - `ApiContractTest` fails on any route that is not in a spec.
3. Implement the new interface method in the controller. Throw `ApiProblem` for refusals.

## CI

The `API contracts` workflow runs when anything here changes:

- **Lint.** The recommended rules plus `escrow-rules.js`:
  - every operation has an `operationId`, a summary, security and a 4xx response;
  - every error is `application/problem+json` only;
  - every body has an example, using synthetic data only;
  - every mutating core and admin operation requires `Idempotency-Key`.
- **Breaking changes.** `oasdiff breaking` runs against the PR's base. A breaking change fails the PR unless `info.version`'s major version changes with it.
- **Reference docs.** Static Redoc pages for core-api and device-api are uploaded as an artifact for partners. The admin spec is never published.

## Swagger UI

Swagger UI is on with the `local` and `staging` profiles only, at `/swagger-ui/index.html`, and shows these files as committed. Production serves neither the specs nor Swagger UI.

Staging shows core-api and device-api. Admin docs live on the admin-api deployable, which comes with roadmap 4.4.
