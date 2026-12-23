# Finaxis Platform

Finaxis Platform is a Kotlin-first Spring Boot OAuth2 resource server for a greenfield SACCO
and core-banking modular monolith. It uses hexagonal architecture and Spring Modulith.

## Architecture and modules

| Module | Responsibility | Current status |
| --- | --- | --- |
| `iam` | Identity, authorization, and tenant context | REST: auth, users, roles (incl. archive), role assignments, permissions, search. |
| `lifecycle` | Organisation, branch, setup FSMs | REST: tenants, branches, memberships, branch assignments, approvals, settings, dates, audit. |
| `accounting` | General-ledger boundary, fiscal calendar, chart of accounts, journals, posting | Services and schema; no REST yet. |
| `notifications` | RabbitMQ listener and JobRunr email over SMTP | Reference event pipeline. |
| `common` | Transitions, audit, context, persistence, and web infrastructure | Shared interfaces. |
| `config` | Application configuration | Infrastructure wiring, not a domain module. |

Authentication is provided by Keycloak; application permissions are the runtime authorization
source of truth.

## Tech stack

| Technology | Version or management |
| --- | --- |
| Kotlin | 2.4.10 |
| Spring Boot | 4.1.0 |
| Java toolchain | 25 |
| jOOQ | 3.21.6 |
| Spring Modulith | 2.1.0 |
| Namastack Outbox | 1.7.1 |
| JobRunr | 8.7.1 (`jobrunr-spring-boot-4-starter`) |
| Bucket4j | 8.19.0 |
| springdoc | 3.0.3 |
| Spring Cloud | 2025.1.2 |
| Flyway and Testcontainers | Spring Boot BOM-managed |
| Spotless | 8.8.0 |
| ktlint | 1.8.0 |
| Detekt | 2.0.0-alpha.5 |
| Checkstyle | 13.7.0 |
| PMD | 7.25.0 |
| SpotBugs tool | 4.10.2 |
| Error Prone core | 2.50.0 |
| ArchUnit | 1.4.2 |
| JaCoCo | 0.8.14 |

## Prerequisites

- JDK 25. The checked-in `.sdkmanrc` selects `25.0.4-graal` (Oracle GraalVM, the newest 25.x
  that `actions/setup-java` can install); CI reads the same file.
- Docker, including Docker Compose.

## Local infrastructure

| Service | Image | Host ports | Notes |
| --- | --- | --- | --- |
| PostgreSQL | `postgres:18.4` | `5433:5432` | `platform` (from `POSTGRES_DB`) and `keycloak`. |
| RabbitMQ | `rabbitmq:4.3.2-management` | `5673:5672`, `15672:15672` | AMQP and management UI. |
| Redis | `redis:8.8.0` | `6379:6379` | Local standalone Redis. |
| Keycloak | `quay.io/keycloak/keycloak:26.6.4` | `8080:8080`, `9000:9000` | `finaxis` realm. |
| Grafana LGTM | `grafana/otel-lgtm:0.28.0` | `3000:3000`, `4318:4318` | Grafana, OTLP HTTP. |

The local infrastructure username and password are both `finaxis` where configured. Keycloak
uses the development administrator credentials `admin` / `admin`, and the imported `finaxis`
realm includes `local.admin` / `local-admin` for the smoke path.

## Getting started

```bash
docker compose up -d postgres redis rabbitmq keycloak
SPRING_PROFILES_ACTIVE=local ./gradlew bootRun
./scripts/local-smoke.sh
```

The three Flyway migrations create the schema, seed the permission catalogue, and seed a bootstrap
tenant with a first administrator (`local.admin`) already linked to the Keycloak realm, so the
smoke path works against an empty database with no manual setup.

If you have a database from before the greenfield migration reset, Flyway will refuse to start with
a checksum mismatch. Wipe it:

```bash
docker compose down -v && docker compose up -d postgres redis rabbitmq keycloak
```

A volume created before `V42` also lacks the application's database roles (`finaxis_app` and
`finaxis_app_login`), which `docker/postgres/initdb` creates only on a fresh volume. The same
`docker compose down -v` fixes it, or run the two statements of
`docker/postgres/initdb/002-application-roles.sql` once as `finaxis`.

The application listens on <http://localhost:8081>. The local smoke script obtains a development
Keycloak token, selects an organisation and branch, then calls the profile endpoint.

JobRunr's local dashboard is available at <http://localhost:8000/dashboard>. It is disabled in
tests and production.

## Database and identifiers

The schema is six Flyway migrations: `V1__foundation_schema.sql` (23 foundation tables),
`V2__platform_reference_data.sql` (54-code permission catalogue, `PLATFORM` organisation and
roles), `V3__bootstrap_tenant_and_administrator.sql` (bootstrap tenant and first administrator),
`V4` (grants the bootstrap role its invite and approve permissions and seeds a checker), `V5`
(26-code accounting permission catalogue), and
`V6__accounting_fiscal_calendar_and_chart_of_accounts.sql` (the fiscal calendar, the chart of
accounts and their two transition logs). Every future change is forward-only.

Every table carries a unique `guid`, a client-suppliable alternate key defaulting to `uuidv7()`
when omitted. Every table that has an `id` uses `id UUID PRIMARY KEY DEFAULT uuidv7()` — generated
by the application (in practice by the database, read back with `RETURNING`) and never supplied by
a client. Two tables have no `id` at all: `api_idempotency_record` keys on
`(scope_organisation_id, idempotency_key)` and `organisation_initial_administrator_bootstrap` keys
on `organisation_id`, so do not expect a `TABLE.ID` field for either. See
[Foundation schema](docs/database/foundation-schema.md),
[ADR 0010](docs/adr/0010-greenfield-migration-reset-and-schema-rewrite.md), and
[ADR 0015](docs/adr/0015-client-suppliable-guid-alternate-key.md).

## Reference event pipeline

Membership activation is the pattern for future domain events: membership activation → Modulith
event → Namastack outbox → RabbitMQ → notifications listener → JobRunr welcome email, which is
sent over SMTP only when `finaxis.email.enabled=true` (default `false`).

## API

Public endpoints are versioned under `/api/v1`. The implemented foundation REST surface covers
auth/profile selection, platform tenant administration, tenant branches, tenant users,
memberships, branch assignments, roles, role assignments, permissions, audit events, business
date, and tenant settings. The canonical contract reference is
[Foundation REST API](docs/api/foundation-api.md).

Scalar API documentation is available at `/scalar` and OpenAPI JSON at `/v3/api-docs` in every
profile, public unless `finaxis.security.api-docs.public-access-enabled` is `false` (default
`true`; see [Production hardening](docs/security/production-hardening.md)).

Foundation REST rules:

- Inbound adapters stay thin and delegate to module-owned application services.
- Queries are bounded and tenant-filtered; every collection endpoint returns the standard
  paginated envelope.
- Every endpoint has an explicit application-layer permission check. Organisation/branch
  selection and tenant settings are intentional service-enforced exceptions.
- Every mutation is idempotent with optional/generated UUID `Idempotency-Key` handling.
- Tenant and branch context are enforced before tenant data is returned or mutated.
- Public JSON uses `snake_case`; business dates use `dd-MM-yyyy`, times use `HH:mm:ss`, and
  datetimes use ISO-8601 offset format.

## Security profiles

The base configuration is for local development. Activate production settings with
`SPRING_PROFILES_ACTIVE=production`. Production enables secure, strict session cookies, explicit
CORS origins, HSTS and CSP, disables development tooling and API documentation, and requires the
active-organisation HMAC secret and the five database connection variables
(`FINAXIS_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD`, `FINAXIS_FLYWAY_USERNAME`, `_PASSWORD`) without
a default. `FINAXIS_PROTECTED_RESOURCE_URL` (the public origin in the OAuth protected-resource
metadata) is recommended; unset, startup logs a warning. See
[production hardening](docs/security/production-hardening.md).

A new production database refuses its first start while the seeded bootstrap identities are
active; see "Bootstrap identities" in the production hardening guide.

## Deployment image

`bootBuildImage` builds one of two deployable images. Both run their bean definitions from Spring
AOT output — AOT is not optional for either — and both are published from the same commit, so a
deployment can build the pair and choose per environment:

```bash
./gradlew bootBuildImage                              # native, :0.0.1-SNAPSHOT
FINAXIS_NATIVE_IMAGE=false ./gradlew bootBuildImage   # JVM,    :0.0.1-SNAPSHOT-jvm
docker compose --profile image up platform
curl -fsS http://localhost:8081/actuator/health
```

The native image starts in ~8 seconds against ~40 for the JVM one, and carries no JVM at all. The
JVM image builds in ~90 seconds rather than ~13 minutes and keeps Spring Modulith's runtime
support — the one capability a native image cannot provide, because it needs ArchUnit to import
class files that an image does not have. Everything else is in both.
`FINAXIS_NATIVE_IMAGE` selects the variant and `FINAXIS_IMAGE_NAME` overrides the reference;
`./gradlew nativeCompile` builds the executable on the host without Docker. CI builds both on
every push.

GraalVM's closed-world assumption means `@ConditionalOnProperty` and `@Profile` are resolved when
the image is built, not when it starts, so the feature set has to be chosen at build time. That
constraint, what the native variant gives up, and how to find the next missing reflection or
serialization hint are covered in
[Native image deployment](docs/operations/native-image-deployment.md).

## Testing

The project maintains unit tests and Spring integration tests. Integration coverage uses
Testcontainers for PostgreSQL, Redis, RabbitMQ, and Grafana LGTM infrastructure boundaries.

## Quality gates

Run the complete local gate with:

```bash
./gradlew qualityGate
```

It runs static analysis, checks, JaCoCo verification (`iam` and `accounting`, each with its own
95% task), and `bootJar`. CI also runs a Qodana job in
`.github/workflows/static-analysis-and-tests.yml`.

## Contributing changes

Two rules govern how work reaches `main`, and [CLAUDE.md](CLAUDE.md) is the authority on both.

**One pull request carries exactly one conventional commit over its base.** Fold review feedback
into that commit by amending rather than adding a follow-up commit, and push with
`--force-with-lease`.

**Prefer a stack of small pull requests over one large one.** Where a change has internal
sequence — a design record, then the migration that transcribes it, then the adapter that uses
it — split it there and branch each pull request off the previous one. Only the base of a stack
branches off `main`. Every branch must pass `./gradlew qualityGate` on its own base, not merely at
the top of the stack. Merge bottom-up, rebasing the remainder after each merge.

## Project status and follow-ups

- Email delivery is over SMTP and off by default (`finaxis.email.enabled=false`); a startup WARN
  says so while it is off.
- `config` intentionally does not declare `@ApplicationModule`; it is infrastructure wiring
  rather than a domain module.
- JaCoCo's enforced coverage rules are scoped to `iam` and `accounting`, one 95% task each.

## Documentation index

| Area | Document |
| --- | --- |
| API | [Foundation REST API](docs/api/foundation-api.md) |
| Architecture | [Accounting foundation](docs/architecture/accounting-foundation.md) |
| Architecture | [Accounting dates and periods](docs/architecture/accounting-dates-and-periods.md) |
| Architecture | [Accounting module boundary](docs/architecture/accounting-module-boundary.md) |
| Architecture | [API governance](docs/architecture/api-governance.md) |
| Architecture | [API versioning](docs/architecture/api-versioning.md) |
| Architecture | [Audit logging](docs/architecture/audit-logging.md) |
| Architecture | [BIAN service landscape](docs/architecture/bian-service-landscape.md) |
| Architecture | [Email delivery](docs/architecture/email-delivery.md) |
| Architecture | [Financial transaction atomicity](docs/architecture/financial-transaction-atomicity.md) |
| Architecture | [Foundation plan](docs/architecture/foundation-implementation-plan.md) |
| Architecture | [FSM transitions](docs/architecture/fsm-transitions.md) |
| Architecture | [JDBC auditing and context](docs/architecture/jdbc-auditing-and-context.md) |
| Architecture | [Lifecycle FSM](docs/architecture/lifecycle-fsm.md) |
| Architecture | [Rate limiting](docs/architecture/rate-limiting.md) |
| Architecture | [Transactional outbox and AMQP](docs/architecture/transactional-outbox-amqp.md) |
| Database | [Accounting schema](docs/database/accounting-erd.md) |
| Database | [Foundation schema](docs/database/foundation-schema.md) |
| Operations | [Bootstrap false-FAILED report](docs/operations/bootstrap-false-failed-report.md) |
| Operations | [Branch provisioning](docs/operations/branch-provisioning.md) |
| Operations | [Business date and COB](docs/operations/business-date.md) |
| Operations | [Native image deployment](docs/operations/native-image-deployment.md) |
| Operations | [Tenant provisioning](docs/operations/tenant-provisioning.md) |
| Operations | [Tenant settings](docs/operations/tenant-settings.md) |
| Security | [Accounting authorization](docs/security/accounting-authorization.md) |
| Security | [Active organisation context](docs/security/active-organisation-context.md) |
| Security | [Audit logging](docs/security/audit-logging.md) |
| Security | [Authorization model](docs/security/authorization-model.md) |
| Security | [Login pre-checks](docs/security/login-prechecks.md) |
| Security | [Production hardening](docs/security/production-hardening.md) |
| Security | [User provisioning and Keycloak](docs/security/user-provisioning-keycloak.md) |
| Development | [Project context](docs/development/common-project-context.md) |
| Development | [Local development](docs/development/local-development.md) |
| Development | [Static analysis](docs/development/static-analysis.md) |
| Development | [Posting benchmark](docs/development/posting-benchmark.md) |

## Decision records

| ADR | Decision |
| --- | --- |
| [0001](docs/adr/0001-active-organisation-context-transport.md) | Active organisation context transport |
| [0002](docs/adr/0002-fsm-transition-infrastructure.md) | FSM transition infrastructure |
| [0003](docs/adr/0003-api-governance-rate-limiting-versioning-pagination.md) | API governance, rate limiting, versioning, pagination |
| [0004](docs/adr/0004-membership-activation-notification-pipeline.md) | Membership activation notification pipeline |
| [0005](docs/adr/0005-organisation-lifecycle-no-hard-delete.md) | Metadata-only deprovisioning, no hard delete |
| [0006](docs/adr/0006-keycloak-outbox-coordination.md) | Keycloak coordination via outbox and idempotent jobs |
| [0007](docs/adr/0007-append-only-audit-log-and-redaction-policy.md) | Append-only audit log with structural redaction |
| [0008](docs/adr/0008-transactional-outbox-over-direct-amqp.md) | Namastack-only transactional outbox |
| [0009](docs/adr/0009-tenant-settings-scope-and-authn-boundary.md) | Tenant settings scope and authentication boundary |
| [0010](docs/adr/0010-greenfield-migration-reset-and-schema-rewrite.md) | Greenfield migration reset and schema rewrite |
| [0011](docs/adr/0011-global-user-with-tenant-membership.md) | Global user account with tenant membership |
| [0012](docs/adr/0012-keycloak-authentication-application-authorization.md) | Keycloak authenticates, the application authorizes |
| [0013](docs/adr/0013-foundation-lifecycle-state-machines.md) | Explicit state machines for tenant, branch, user, membership |
| [0014](docs/adr/0014-spring-data-jdbc-auditing.md) | Spring Data JDBC auditing alongside jOOQ write paths |
| [0015](docs/adr/0015-client-suppliable-guid-alternate-key.md) | Application-owned UUIDv7 keys and a client-suppliable `guid` |
| [0016](docs/adr/0016-email-delivery-transport-and-retry-classification.md) | Email delivery transport and retry classification |
| [0017](docs/adr/0017-bian-semantic-reference-architecture.md) | BIAN as semantic reference architecture |
| [0018](docs/adr/0018-financial-transaction-atomicity-invariant.md) | Financial transaction atomicity invariant |
| [0019](docs/adr/0019-accounting-money-representation-and-rounding.md) | Accounting money representation and rounding |
| [0020](docs/adr/0020-immutable-ledger-and-reversal-only-correction.md) | Immutable ledger and reversal-only correction |
| [0021](docs/adr/0021-accounting-permission-catalogue-and-privileged-operations.md) | Accounting permission catalogue and privileged operations |
| [0022](docs/adr/0022-accounting-date-and-fiscal-period-concurrency.md) | Accounting date semantics and fiscal-period concurrency |
| [0023](docs/adr/0023-posting-idempotency-and-account-locking.md) | Posting idempotency claim ordering and posting-time account locking |
| [0024](docs/adr/0024-journal-line-append-guard-and-trigger-policy.md) | Journal-line append guard, and when a database trigger is justified |
| [0025](docs/adr/0025-serializable-posting-and-the-covering-period-lock.md) | Serializable posting, and the covering-period lock |

Historical planning, specification, and audit artifacts are archived under `docs/archive/`.
