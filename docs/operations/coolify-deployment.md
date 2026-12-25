# Coolify Deployment

> Upgrading from a release that used RabbitMQ: drain it first, see
> [background-jobs.md](background-jobs.md#upgrading-to-the-release-without-rabbitmq).

CI builds the JVM image (see [native-image-deployment.md](native-image-deployment.md) for how the
JVM and native variants differ) and pushes it to GHCR on every push to `main`
(`.github/workflows/container-image.yml`), then calls a Coolify deploy webhook. Coolify pulls the
image rather than building it — the application resource is configured as a **Docker Image**
deployment, not a Coolify-native build from source.

## One-time Coolify application setup

- **Resource type:** Docker Image.
- **Image:** `ghcr.io/kevogaba/finaxis-platform:main-jvm` — the floating tag CI pushes on every
  merge to `main`. The namespace is the GitHub account owning this repository, not a project
  name: GHCR scopes every package to an owner and refuses a push anywhere else.
  `…:sha-<short-sha>-run<run-number>-jvm` tags are also pushed,
  immutable, and are the rollback target if `main-jvm` ever needs to roll back to a specific
  build. The run number is part of the tag because re-running the workflow for the *same* commit
  with different repository variables — the documented way to flip a CI-build-time switch below
  — would otherwise silently overwrite the previous rollback tag with a differently-configured
  image under the same name.
- **Registry credentials:** the Coolify **host** needs `docker login ghcr.io` configured with a
  `read:packages` personal access token, because GHCR packages are private by default. This is
  configured once in Coolify's registry credentials, not per-deployment. **This is the most common
  cause of "the webhook fired but nothing deployed"** — check it first if a deploy silently does
  nothing.
- **Port:** `8081`.
- **Health check path:** `/actuator/health`. It includes the job worker, so it is `DOWN` while a
  worker this container should run is stopped. `/actuator/health/readiness` and
  `/actuator/health/liveness` are reachable unauthenticated too; see
  `docs/operations/background-jobs.md` for what each means.
- **Container health command:** the image ships `thc` (Paketo health-checker), because its run
  image has no shell or curl and a buildpack image cannot embed a Docker `HEALTHCHECK`. Where
  Coolify asks for a command rather than a path, use `launcher -- /workspace/health-check`.
  The launcher applies the image's `THC_*` defaults; `/workspace/health-check` run directly does
  not. It probes `/actuator/health` on port 8081 and exits 0 when healthy.
- Coolify sits in front of the application as a reverse proxy (Traefik).
  `server.request.header.forwarded.strategy: web-server` believes Traefik's `X-Forwarded-*` headers
  **only** once `FINAXIS_CLIENT_IP_TRUSTED_PROXIES` names Traefik [^client-ip]; until then the
  client address, scheme and port the application sees are Traefik's connection's (#256), HSTS is
  not sent and a same-origin browser request is refused as CORS. Set it before, or with, the first
  deploy of this release; the `production` profile logs a startup `WARN` while it is empty.

## Required environment variables

Existing infrastructure — Redis, Postgres, and Keycloak already run outside this
deployment and are not provisioned by it:

| Variable | Notes |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | `production` |
| `FINAXIS_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | No default — startup fails fast without any of the three. The **application** login role, never the schema owner [^db-roles] |
| `FINAXIS_FLYWAY_USERNAME` / `_PASSWORD` | No default — startup fails fast without either. The schema **owner** Flyway migrates as [^db-roles] |
| `FINAXIS_DATABASE_APP_ROLE` | Optional: the group role V42 grants (default `finaxis_app`) [^db-roles] |
| `FINAXIS_REDIS_HOST` / `_PORT` | Optional: `FINAXIS_REDIS_TIMEOUT` (default `2s`, cache and session) and `FINAXIS_RATE_LIMIT_REDIS_TIMEOUT` (default `5s`, the rate limiter, which fails open after it) |
| `FINAXIS_SIGNING_KEYS_TIMEOUT` / `_OUTAGE_TOLERANCE` | Optional: how long a request for Keycloak's signing keys may take (default `5s`), and how long the last ones received are still accepted while Keycloak is down (default `1h`). See "When Redis or Keycloak is down" in `docs/security/active-organisation-context.md` |
| `FINAXIS_DEPLOYMENT_MARKETS` | **Required, no default** — startup fails fast without it. The comma-separated ISO 3166-1 alpha-2 countries this deployment serves, for example `TZ`; each is two upper-case letters, none listed twice (ADR 0060 D8). A tenant draft whose country is outside them is refused (`regulatory.market_not_deployed`). **Set it before upgrading to the release that has `V65`**: that release refuses to start without it, so a missed variable stops the upgrade rather than a tenant. Exactly one market per production deployment; see [country-deployments.md](country-deployments.md). |
| `FINAXIS_DEPLOYMENT_MARKET_CHECK` | Optional: `FAIL` (default), `WARN` or `OFF` (#514, ADR 0060 D8, Q13). `FAIL` refuses the start while a live tenant (`PROVISIONING`, `ACTIVE`, `SUSPENDED`, `DEPROVISIONING`) has a country outside `FINAXIS_DEPLOYMENT_MARKETS`; `WARN` logs it at `ERROR` and starts; `OFF` does not check. Never `OFF` in production. [country-deployments.md](country-deployments.md), "Start-up checks" |
| `FINAXIS_DEPLOYMENT_BINDING_CHECK` | Optional: `WARN` (default), `FAIL` or `OFF` (#514, ADR 0060 Q13). An `ACTIVE` or `SUSPENDED` tenant with no regulatory binding in force on its business date is logged at `WARN`; `FAIL` refuses the start until every one is bound. [country-deployments.md](country-deployments.md), "Start-up checks" |
| `FINAXIS_SECURITY_FIRST_PLATFORM_ADMINISTRATORS_SUBJECTS` | Optional, empty by default. One or two Keycloak subjects (lower-case UUIDs, comma-separated) who become the first platform administrators of a new database; ignored once one has signed in. Remove it afterwards. `docs/security/production-hardening.md`, "First platform administrators" (#719). |
| `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK` | Optional: `FAIL` (default under `production`), `WARN` or `OFF` (`OFF` for the base profile). `FAIL` refuses the start while `local.admin` or `local.checker` holds an `ACTIVE` membership in any organisation (#477). **Every new production database needs `WARN` for its first start**, because `V3` and `V4` seed both memberships; then see [country-deployments.md](country-deployments.md), section 7. **Upgrade note:** an existing production deployment with either identity `ACTIVE` refuses to start on the release that adds this check, until each membership is revoked or suspended, or the variable is set to `WARN` with the owner's signed waiver. Never `OFF` in production. |
| `FINAXIS_KEYCLOAK_ISSUER_URI` | **Must be the public URL** [^issuer] |
| `FINAXIS_KEYCLOAK_AUDIENCE` | |
| `FINAXIS_ACTIVE_ORGANISATION_CONTEXT_SECRET` | No default — startup fails fast without it |
| `FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET` | No default: startup fails fast without it. At least 32 characters; keys the stored idempotency request fingerprint (HMAC-SHA256, ADR 0062 P11). The same on every instance. A retry of a request stored under another key, or by a release before the fingerprint was keyed, is refused `409 idempotency_key_reused` for the record's retention (24 hours by default), so deploy and rotate when no retry is in flight |
| `FINAXIS_ACCOUNTING_LEDGER_CURSOR_SECRET` | No default — startup fails fast without it. At least 32 characters; seals the general-ledger page cursor (an HMAC key, distinct from the one above). Rotating it only invalidates cursors in flight (they live 30 minutes) |
| `FINAXIS_DATA_KEYS_KEK_ID` | No default — startup fails fast without it. Lower-case letters and digits, 1 to 32 characters; names the key-encryption key (KEK) that wraps every tenant data key (#505) |
| `FINAXIS_DATA_KEYS_KEK` | No default — startup fails fast without it. Base64 of exactly 32 bytes (`openssl rand -base64 32`). Losing it makes every tenant's encrypted data unreadable; rotate it by the runbook, `docs/operations/tenant-data-keys.md` |
| `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>` | Optional. Base64 of 32 bytes of a retired KEK whose lower-case id is `<ID>`; it stays set until a KEK re-wrap reports `remaining` `0` (`docs/operations/tenant-data-keys.md`) |
| `FINAXIS_SMS_PROVIDER` | **Required, no default**: startup fails fast without it. `NONE` sends no text message (SMS member messages end `SKIPPED`). `LOG` is refused in production; no market provider adapter exists yet (#536) |
| `FINAXIS_DOCUMENTS_ENDPOINT` | No default: startup fails fast without it. The URL of the S3-compatible document store (#535) |
| `FINAXIS_DOCUMENTS_REGION` | No default. The region the store expects (any value for a store that has none) |
| `FINAXIS_DOCUMENTS_BUCKET` | No default. An existing private bucket; the application never creates it |
| `FINAXIS_DOCUMENTS_ACCESS_KEY`, `FINAXIS_DOCUMENTS_SECRET_KEY` | No default. Credentials that may put, get and delete objects in that bucket |
| `FINAXIS_DOCUMENTS_MAX_CONCURRENT_UPLOADS` | Optional: `4`. Each upload holds two pool connections; a value not below the pool size refuses the start |
| `FINAXIS_DOCUMENTS_MAX_CONCURRENT_DOWNLOADS` | Optional: `4`. Downloads at once in one container; one more waits 2 seconds for a place, then is refused with a `503` |
| `FINAXIS_DOCUMENTS_API_CALL_TIMEOUT`, `FINAXIS_DOCUMENTS_TIME_LIMIT` | Optional: `15s` and `20s`. The client's own limit on one call, and the backstop behind it: raise both together, the second above the first |
| `FINAXIS_DOCUMENTS_PATH_STYLE`, `FINAXIS_DOCUMENTS_CHECKSUM_MODE` | Optional: `true` and `WHEN_REQUIRED` (or `WHEN_SUPPORTED`). Prove the chosen store with a smoke upload, read and purge before use |
| `FINAXIS_CORS_ALLOWED_ORIGINS` | |
| `FINAXIS_CLIENT_IP_TRUSTED_PROXIES` | **Required behind Traefik**: its address [^client-ip] |
| `FINAXIS_PROTECTED_RESOURCE_URL` | Recommended: the public `https` origin [^resource] |

[^client-ip]: Traefik's own container address (pinned), or a dedicated network that only Traefik
  and the app join; never the shared Coolify network or its range, which every co-hosted container
  and the bridge gateway can reach the app from. See production-hardening.md ("Forwarded
  headers"). Unset, no forwarded header is believed: audit rows, the access log and anonymous rate
  limits name Traefik's address (one shared anonymous bucket); URLs the app builds, such as the
  `401` challenge's `resource_metadata`, carry `http` and port `8081` (the host is the public one
  Traefik passes through); no response carries HSTS; and a same-origin browser request (the docs
  page's "try it") is judged cross-origin and refused with `403` unless the public origin is in
  `FINAXIS_CORS_ALLOWED_ORIGINS`.
[^resource]: The `resource` of the public `/.well-known/oauth-protected-resource` document
  (#253), such as `https://api.finaxis.example`: an origin only, no path. When set, never read
  from a request header. No default; unset, the app still boots, logs one startup `WARN` and
  publishes the request's origin instead. Recommended before merging the release that introduces
  it (every merge deploys). A set but invalid value fails startup. See production-hardening.md
  ("Protected-resource metadata").
[^db-roles]: Two roles, see "Database roles" below. Flyway uses the datasource URL with the
  owner's credentials; the application's pool uses the login role.
[^issuer]: Reachable both by the app container and by whatever URL clients use to obtain tokens.
  Keycloak stamps each token with the issuer URL the caller used; an internal-only hostname here
  401s every request — the same trap `compose.yaml` documents for local host networking.

## Database roles

The application does **not** connect as the role that owns the schema (issue #359, `V42`).
PostgreSQL never applies a `REVOKE` to a table's owner, so an application connected as the owner
could update, delete or truncate committed journal rows whatever the migrations revoke.

| Role | Kind | Used by | Holds |
| --- | --- | --- | --- |
| `finaxis` (`FINAXIS_FLYWAY_USERNAME`) | LOGIN, owns database and schemas | Flyway only | Everything: it creates every table |
| `finaxis_app` (`FINAXIS_DATABASE_APP_ROLE`) | NOLOGIN group role | — | What `V42` grants: DML on application tables, `SELECT, INSERT` only on the ledger, `USAGE` on `public` (no `CREATE`), `USAGE, CREATE` on `platform_runtime` |
| e.g. `finaxis_app_login` (`FINAXIS_DATASOURCE_USERNAME`) | LOGIN, member of `finaxis_app` | The application's pool | What it inherits, and the starter tables it creates |

**All five connection variables are required.** `FINAXIS_DATASOURCE_URL`,
`FINAXIS_DATASOURCE_USERNAME`, `FINAXIS_DATASOURCE_PASSWORD`, `FINAXIS_FLYWAY_USERNAME` and
`FINAXIS_FLYWAY_PASSWORD` have no default in the `production` profile (#397): the defaults in
`application.yaml` are the local `compose.yaml` database's, and a production start without any of
the five, or with one set but empty, fails fast at startup (the datasource or migration is
refused). The failure is the driver's or PostgreSQL's, so it does not always name the variable:
check all five. A blank `FINAXIS_DATASOURCE_URL` makes Spring Boot fall back to an embedded
database, so that start fails with an H2 error on `V1` instead of naming the variable.

**Upgrade warning.** Before this release `FINAXIS_DATASOURCE_USERNAME` was the owner. Adding
`FINAXIS_FLYWAY_USERNAME`/`_PASSWORD` while leaving the datasource variable as the owner is
**refused at startup**: `DatabaseApplicationRoleCheck` stops the application when its pool's role
owns `journal_line`, is a member of its owner, is a superuser, or holds on a table `V42` narrows
more than `V42` leaves it (`UPDATE`, `DELETE` or `TRUNCATE`, `journal_entry` included, or a
column-level `UPDATE` beyond `posting_request`'s and the reconciliation evidence's documented
columns), and the log names this section. Starter-managed tables still in `public` do not stop
the start: they are logged at `ERROR` with the step below. Point
`FINAXIS_DATASOURCE_USERNAME`/`_PASSWORD` at the login role below.
`FINAXIS_DATABASE_APPLICATION_ROLE_CHECK` (`FAIL` by default, `WARN`, `OFF`) exists for local
experiments only; never set it in a deployment.

One-time operator steps, before the first deploy of the release that carries `V42`, as a role with
`CREATEROLE` (the owner may be it):

```sql
CREATE ROLE finaxis_app NOLOGIN;  -- V42 creates it when absent and the owner may
CREATE ROLE finaxis_app_login LOGIN PASSWORD '<secret>' IN ROLE finaxis_app;
```

- The owner must own the application database's `public` schema, because `V42` revokes `CREATE`
  on it from `PUBLIC` and the application role, and must be able to create the schema
  `platform_runtime` (it owns the database).
- If `finaxis_app` does not exist and the owner lacks `CREATEROLE`, `V42` fails naming this step;
  create the role and restart: Flyway runs `V42` again.
- The login role must be an ordinary role: no `SUPERUSER`, `BYPASSRLS`, `CREATEROLE` and no
  membership of the owner role, or every `REVOKE` is moot (and the startup check refuses it).
- **`spring.flyway.postgresql.transactional-lock: false` stays** whichever role migrates: under a
  transactional lock Flyway hangs at the first `CREATE INDEX CONCURRENTLY` migration (`V25`).
- **The starter-managed tables live in `platform_runtime`.** JobRunr, the Namastack outbox and
  Spring Modulith's `event_publication` create their tables at application start through the pool,
  unqualified; the pool's search path is `platform_runtime, public`
  (`spring.datasource.hikari.data-source-properties[currentSchema]`), so they land in
  `platform_runtime` and the login role owns them. The application role may create nowhere else:
  anything it could create in `public` would sit on the owner's search path, where a planted
  overload (`public.lower(varchar)`) runs with the owner's rights when Flyway calls it. Never add
  `platform_runtime` to the owner's search path, and never name the owner `platform_runtime`.
- **A database whose owner created the starter tables in `public` before this release** (a
  greenfield deployment has none) moves them once, with the application stopped, before the
  release's first start. `ALTER ... OWNER TO` a role needs the right to `SET ROLE` to it, which a
  non-superuser owner does not have, so step 1 grants it and step 3 takes it back; it also needs
  the new owner to hold `CREATE` on the destination schema, which `V42`'s own grant has not yet
  given because the release has not started, so step 2 makes that grant (the one `V42` makes,
  repeated harmlessly) before it moves anything:

  ```sql
  -- 1. As a role with ADMIN OPTION on the login role (the role that created it, or a superuser):
  GRANT finaxis_app_login TO finaxis;
  -- 2. As finaxis, the owner:
  CREATE SCHEMA IF NOT EXISTS platform_runtime;
  GRANT USAGE, CREATE ON SCHEMA platform_runtime TO finaxis_app;
  DO $$
  DECLARE
      r record;
  BEGIN
      FOR r IN
          SELECT c.relname, CASE c.relkind WHEN 'v' THEN 'VIEW' ELSE 'TABLE' END AS kind
          FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v')
            AND (c.relname LIKE 'jobrunr\_%' OR c.relname LIKE 'outbox\_%'
                 OR c.relname LIKE 'event\_publication%')
      LOOP
          EXECUTE format('ALTER %s public.%I SET SCHEMA platform_runtime', r.kind, r.relname);
          EXECUTE format('ALTER %s platform_runtime.%I OWNER TO finaxis_app_login', r.kind,
              r.relname);
      END LOOP;
  END $$;
  -- 3. As the role of step 1:
  REVOKE finaxis_app_login FROM finaxis;
  ```

  The starters run `CREATE ... IF NOT EXISTS` at every start, which needs ownership; left in
  `public`, they are shadowed by new, empty tables in `platform_runtime`, and the jobs, outbox
  records and events in `public` are not processed. `DatabaseApplicationRoleCheck` therefore logs
  at `ERROR`, at every start while a `jobrunr_*`, `outbox_*` or `event_publication*` table is in
  `public` (#391), naming them and this section. It never stops the start (in `OFF` it logs
  nothing): the application runs on its shadows. To repair a deployment that started without the
  move, stop the application. Step 2's `SET SCHEMA` would fail on the shadows' names, so deal with
  each shadow in `platform_runtime` first, as the owner, which may drop it because it owns the
  schema (`V44`):

  - **It holds only bookkeeping**, which the starters write themselves and rewrite at the next
    start: JobRunr's `jobrunr_migrations`, `jobrunr_backgroundjobservers` and
    `jobrunr_metadata` rows, and the Namastack outbox's instance rows. The same holds for
    `jobrunr_recurring_jobs`: the application registers its recurring jobs again at every start,
    so copying them into `public` would collide on every id. Drop it
    (`DROP TABLE platform_runtime.<name> CASCADE`). Nothing is lost: it is re-created at the next
    start.
  - **It holds real rows**: jobs in `jobrunr_jobs`, records in
    `outbox_record`, or events in `event_publication`. These were written while the application
    ran on the shadows. Dropping the table loses them: the jobs never run, and the integration
    events and outbox messages are never published. So move or copy them deliberately first. For
    example, `INSERT INTO public.<name> SELECT * FROM platform_runtime.<name>` when the columns
    match, after checking that no key collides with a row already in `public`. Then drop the
    shadow.

  Check each table with `SELECT count(*) FROM platform_runtime.<name>`, then run the three steps
  above. Do not start the application between the drops and step 3, or the starters create the
  shadows again.
- **Recovering from a start the check refused.** `DatabaseApplicationRoleCheck` runs once every
  singleton exists, which is *after* the starters have created their tables. A pool that was
  connected as the owner therefore leaves behind, in `platform_runtime`, tables the **owner** owns:
  the application role does not own them and cannot alter them, which a starter that upgrades its
  own tables (JobRunr) does. The refused start never reached its runners, so they hold the
  starters' own bookkeeping (JobRunr's migration and server rows) and no jobs, outbox records or
  events. With the application stopped, look first, as the owner:

  ```sql
  SELECT c.relname, pg_get_userbyid(c.relowner) AS owner
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
  WHERE n.nspname = 'platform_runtime' AND c.relkind IN ('r', 'p')
  ORDER BY c.relname;
  ```

  Every row owned by the login role is a table the application created correctly and is left
  alone. If the rows owned by the owner hold nothing you need (`SELECT count(*)` on
  `outbox_record`, `event_publication` and `jobrunr_jobs` answers 0), drop only those, as the
  owner, then restart with `FINAXIS_DATASOURCE_USERNAME` set to the login role. Never drop a table
  the login role owns, and never the schema itself, whose grants `V42` wrote once:

  ```sql
  DO $$
  DECLARE
      r record;
  BEGIN
      FOR r IN
          SELECT c.relname
          FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'platform_runtime' AND c.relkind IN ('r', 'p')
            AND c.relowner = (SELECT oid FROM pg_roles WHERE rolname = current_user)
      LOOP
          EXECUTE format('DROP TABLE platform_runtime.%I CASCADE', r.relname);
      END LOOP;
  END $$;
  ```

  The tables in `public` of a database that predates this release are not touched by it: they hold
  the real data and move only by the step above. Running the check before the starters'
  initialisers would remove the need for this recovery; it is not done, because it needs a hook of
  its own ahead of every starter, and the recovery is two statements.
- `audit_event` keeps `DELETE` for the application role, because the retention job
  (`finaxis.audit.retention.mode`, ADR 0042) runs in the application. **The privilege is the whole
  table's**: the application role can delete *any* audit row, not only the `INFO`/`SUCCESS` rows
  older than `max(stored, 2555)` days the job deletes. That limit is application code
  (`JooqAuditRetentionStore.deleteBatch`), not the database; a separate deletion role is later
  work. It has no `UPDATE`.

What the application role holds is pinned table by table, and its schema privileges, by
`ApplicationRolePrivilegesTests`; see `docs/database/accounting-erd.md` ("Database privileges").

## The operational switches

Each of these behaves differently depending on whether it's read as a plain property at runtime,
or gates which Spring bean gets registered — the latter is frozen at CI build time under this
repository's mandatory Spring AOT processing (`docs/superpowers/specs/2026-09-06-production-
readiness-coolify-deployment-design.md` has the full empirical verification).

| Switch | Coolify runtime toggle? | Variable(s) |
| --- | --- | --- |
| Job worker | **Yes** | `FINAXIS_JOBS_WORKER_ENABLED` (default `true`); all job settings are in `background-jobs.md` |
| Job dashboard | **Yes** | `FINAXIS_JOBS_DASHBOARD_ENABLED` (default `false` in production; needs its username and password) |
| Email | **Yes** | `FINAXIS_EMAIL_ENABLED` (default `false`) [^email] |
| API docs (Scalar/OpenAPI) | **Yes** [^api-docs] | `FINAXIS_API_DOCS_ENABLED` (production default `false`; also turns on Scalar and public access), `FINAXIS_SCALAR_ENABLED`, `FINAXIS_API_DOCS_PUBLIC_ACCESS_ENABLED` |
| Sentry | **Yes** | `FINAXIS_SENTRY_ENABLED` (default `true`), `FINAXIS_SENTRY_DSN`, `FINAXIS_DEPLOYMENT_ENVIRONMENT`; also `FINAXIS_SENTRY_ENABLE_CACHE_TRACING`, `FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO` (sends the principal and client IP, see production-hardening.md), `FINAXIS_SENTRY_USE_GIT_COMMIT_ID_AS_RELEASE` (all default `true`) |
| OTel endpoints/sampling/resource attributes | **Yes** | `OTEL_EXPORTER_OTLP_*_ENDPOINT`, `FINAXIS_TRACING_SAMPLING_PROBABILITY` [^otel-endpoints] |
| OTel master on/off + per-signal export | **No** — CI build-time only [^otel] | not a Coolify variable |
| Keycloak admin (user provisioning into Keycloak) | **Yes** | `FINAXIS_KEYCLOAK_ADMIN_ENABLED` (default `false`) [^keycloak-admin] |
| Rate limiting | **Yes** | `FINAXIS_RATE_LIMIT_ENABLED` (default `true`); see `docs/architecture/rate-limiting.md` |

[^email]: Once enabled, also needs `FINAXIS_SMTP_HOST`/`_PORT`/`_USERNAME`/`_PASSWORD`,
  `FINAXIS_EMAIL_FROM_ADDRESS`, `FINAXIS_EMAIL_APP_BASE_URL`.
[^api-docs]: Off by default in production. Serving Scalar publicly also serves a relaxed,
  docs-compatible Content-Security-Policy on *every* response in place of the configured strict
  one — see production-hardening.md. Takes effect at the next container start.
[^otel-endpoints]: Also `OTEL_SERVICE_NAME`/`_NAMESPACE`, `FINAXIS_DEPLOYMENT_ENVIRONMENT`,
  `FINAXIS_SERVICE_VERSION`. One collector for all three signals needs only
  `OTEL_EXPORTER_OTLP_ENDPOINT` (its base URL, e.g. `http://collector:4318`; each exporter appends
  `/v1/traces`, `/v1/logs` or `/v1/metrics`); a per-signal `OTEL_EXPORTER_OTLP_<SIGNAL>_ENDPOINT`
  (a full URL) overrides it for that signal. With neither set, the exporters use
  `http://localhost:4318`.
[^otel]: `management.opentelemetry.enabled` and its three per-signal export flags are Spring
  Boot's own auto-configuration, frozen at image-build time. All four are set at build time via
  the GitHub Actions repo variables `FINAXIS_OTEL_ENABLED`, `FINAXIS_OTEL_TRACES_ENABLED`,
  `FINAXIS_OTEL_METRICS_ENABLED`, `FINAXIS_OTEL_LOGS_ENABLED` (each defaults `'true'`) — flipping
  one means setting the repo variable and re-running the workflow, not a Coolify environment
  change.
[^keycloak-admin]: `finaxis.keycloak.admin.enabled` gates `KeycloakAdminGateway`, the client used
  to provision an approved user into Keycloak; its disabled fallback throws
  `IdentityProvisioningException` on every call, so the step fails instead of silently no-opping.
  Takes effect at the next container start. Turning it on also needs
  `FINAXIS_KEYCLOAK_ADMIN_SERVER_URL`, `FINAXIS_KEYCLOAK_ADMIN_REALM`,
  `FINAXIS_KEYCLOAK_ADMIN_CLIENT_ID` and `FINAXIS_KEYCLOAK_ADMIN_CLIENT_SECRET`: **with it on and
  the secret missing or blank, the application refuses to start**. Set it on the production
  application only, so that a preview deployment never writes users into the production realm.

## Repository setup (once, in GitHub)

- **Secrets:** `COOLIFY_WEBHOOK` (the application's deploy webhook URL, from its Coolify UI) and
  `COOLIFY_TOKEN` (a Coolify API token).
- **Variables** (optional; each already defaults to its current behaviour in the workflow):
  `FINAXIS_OTEL_ENABLED`, `FINAXIS_OTEL_TRACES_ENABLED`, `FINAXIS_OTEL_METRICS_ENABLED`,
  `FINAXIS_OTEL_LOGS_ENABLED` (all default `'true'`). Set one and re-run the workflow to flip a
  build-time switch without an image rebuild's worth of code changes — just a workflow re-run.
  `FINAXIS_KEYCLOAK_ADMIN_ENABLED` is no longer one of them: it is a Coolify variable, and a
  repository variable of that name has no effect.

## Deployment flow

1. A pull request merges to `main`.
2. `.github/workflows/container-image.yml`'s `jvm-image` job builds the image with
   `./gradlew bootBuildImage`, pushes `sha-<commit-sha>-jvm`, `main-jvm` and `latest` to GHCR,
   then calls the Coolify deploy webhook.
3. Coolify pulls `main-jvm` and restarts the application container.
4. Coolify polls `/actuator/health` to judge whether the deploy succeeded.

This is fully automatic — every merge to `main` deploys. Publishing and deploying are main-only:
the GHCR login, the tags, the push and the webhook call run only when
`github.ref == 'refs/heads/main'`. A manual `workflow_dispatch` against some other branch still
builds the JVM image and reports it, but publishes and deploys nothing and cannot touch `latest`;
that is how a build change is proven in CI before it merges. Re-running an existing push-triggered
run (the way to pick up a changed repository variable for the same commit) keeps its original
`main` ref and still publishes. The `native-image` job runs only on a manual dispatch with its
`native` input ticked, is never pushed to GHCR, and Coolify never deploys it.

Pull requests do not build the image, but the `Static Analysis` job runs Spring AOT with the
image build's settings (`./gradlew -PenableAot=true compileAotJava`), the step that stops
`bootBuildImage` when a dependency AOT cannot process arrives, so that failure is a red pull
request and not a red `main`.
