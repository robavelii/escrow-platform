# Backend

Kotlin + Spring Boot 4 modular monolith (Spring Modulith) on PostgreSQL 17.

## Requirements

- JDK 21
- Docker (for the local database and for Testcontainers-based tests)

## Commands

```bash
docker compose -f ../infra/docker-compose.yml up -d   # local Postgres
./gradlew bootRun                                     # run the API on :8080
./gradlew build                                       # compile, ktlint, all tests
./gradlew ktlintFormat                                # auto-format
```

## Layout

`src/main/kotlin/et/escrow/<module>`: each direct sub-package of `et.escrow` is a Spring Modulith application module. `ModularityTests` fails the build if one module reaches into another module's internals.

| Module | Responsibility |
|---|---|
| `shared` | Money (integer centimes) and identifier types used by every module |
