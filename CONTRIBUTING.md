# Contributing

## Workflow

1. Branch from `main` using the naming convention below.
2. Commit in small, logical steps using Conventional Commits.
3. Open a pull request against `main`. CI must be green before merge.
4. Squash-merge. The PR title becomes the commit on `main`, so it must follow Conventional Commits too.

Nobody pushes directly to `main`.

## Branch names

`<type>/<short-kebab-description>`

| Type | Use for |
|---|---|
| `feat/` | New user-facing or domain functionality |
| `fix/` | Bug fixes |
| `chore/` | Tooling, dependencies, repo maintenance |
| `ci/` | CI/CD pipelines |
| `docs/` | Documentation only |
| `refactor/` | Code changes with no behaviour change |
| `test/` | Tests only |
| `perf/` | Performance improvements |
| `security/` | Security hardening |

Examples: `feat/ledger-posting`, `fix/deposit-matcher-rounding`, `ci/android-release-build`.

## Commit messages

Use [Conventional Commits](https://www.conventionalcommits.org/): `type(scope): summary`.

- Scopes: `backend`, `ledger`, `escrow`, `payments`, `ussd-manager`, `infra`, `docs`, `ci`.
- Examples: `feat(ledger): reject unbalanced journal transactions`, `fix(ussd-manager): fail closed when attestation is unavailable`.

## Definition of done for a PR

- Tests cover the change. Money and state-machine logic needs both unit tests and database-level tests.
- `./gradlew build` passes locally for every module touched.
- No secrets, PINs, phone numbers or real SMS content in code, fixtures or logs. Fixtures must be redacted.
- Any migration is forward-only and reviewed for locking impact.

## Money rules (non-negotiable)

- Amounts are integer centimes (`Long` / `BIGINT`). Never `Double`, `Float` or `BigDecimal` arithmetic in domain code.
- Ledger rows are never updated or deleted. Corrections are compensating entries.
- An `UNKNOWN` payout outcome is never retried automatically.
