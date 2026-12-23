# Country deployments and the tenant-segregation test

Operator guide for a country deployment: one running copy of the application, its database and
its infrastructure per country (ADR 0060 D8), the start-up checks that refuse a database holding
tenants the deployment does not serve (#514, decision B), and the tenant-segregation suite that
proves each tenant's data is kept from every other tenant on every build (W6 step 4). The design is
in `docs/adr/0060-regulatory-packs-and-market-policy.md` (D8, D11, W6, Q6, Q13) and
`docs/database/regulatory-erd.md` ("As built (#514)"). The code is `regulatory` (the checks) and
`src/test/kotlin/com/finaxis/platform/segregation` (the suite).

Every statement here is what the code does at this commit unless it is marked **owner to
confirm**. The owner-confirmation list is in section 10.

## 1. Purpose and sources

- **Why one deployment per country.** As the epic reads the regulators' data-residency
  expectations, a SACCO's member and tenant data stays in-country (ADR 0060 D8). The application
  therefore never serves two countries from one database. The shared artefact is the container
  image; nothing else is shared.
- **Segregation.** SASRA draft *Guidelines on ICT for Regulated SACCO Societies* section 4.2.k asks
  for segregation of each tenant's data and an annual test of it. Section 12.3.4 and Tanzania's
  Personal Data Protection Act 2022 (cross-border transfer) are cited by the epic. **The texts of
  SASRA 4.2.k, 12.3.4 and the PDPA 2022 were not re-read when this runbook was written**; the
  references are the epic's (ADR 0060, "What could not be verified"). Owner to confirm them.
- **Sources in this repository.** `docs/adr/0060-regulatory-packs-and-market-policy.md`,
  `docs/database/regulatory-erd.md`, `docs/operations/tenant-data-keys.md`,
  `docs/operations/coolify-deployment.md`, `docs/operations/tenant-provisioning.md`.

## 2. Topology

Each country deployment holds, in that country:

- the application (one image, configured by its environment variables);
- its PostgreSQL database and that database's backups and WAL archive;
- its Redis (HTTP sessions and the effective-permission cache);
- its Keycloak realm (or realms, owner to confirm: see O9 in section 10);
- its secret store, which holds the key-encryption key of section 5.

Nothing is shared between countries except the image. **Never point two deployments at one
database**, and never point one deployment at another country's Redis.

`FINAXIS_DEPLOYMENT_MARKETS` names **exactly one market in production** (`KE` or `TZ`). The
production profile has no default for it, so an instance without the variable does not start
(`application-production.yaml`). The two-market default `KE,TZ` in `application.yaml` is for
development and tests. The property stays a list, so the rule is a runbook rule, not a code rule
(owner decision O5, option A, recorded in ADR 0060 D8 and the ERD).

## 3. In-country data

What holds personal or tenant data, and where it must live:

| Store | What it holds | Must be in the deployment's country |
| --- | --- | --- |
| PostgreSQL | Tenants, members, accounting ledger, audit events, encrypted tenant data | Yes |
| Database backups and WAL archive | A copy of all of the above | Yes |
| Redis | HTTP sessions (active-organisation context) and the permission cache | Yes |
| JobRunr and outbox tables (in `platform_runtime`) | Job inputs and outbox records: tenant and member identifiers | Yes |
| Application logs | Request logs and start-up lines | **Owner to confirm** the content and location |
| Sentry and OTLP telemetry (traces, logs, metrics) | Request metadata; the Sentry principal when enabled | **Owner to confirm** in-country hosting, or confirm no personal data is sent |
| Mail provider (SMTP) | Welcome and invitation emails | **Owner to confirm** |

`FINAXIS_SENTRY_DATA_COLLECTION_USER_INFO` sends the principal and client IP to Sentry when set
(`docs/operations/coolify-deployment.md`, "Required environment variables"); leave it off unless
the Sentry destination is confirmed as in-country. The configuration names are in that document.

## 4. Backups and restores

- **Where.** In-country only: the backup target is in the deployment's country and its encryption
  key is held there (owner to confirm the backup provider and its location).
- **Retention.** Owner decision (O9). Not set in this repository.
- **Restore test.** Owner to confirm the cadence (the runbook proposes quarterly). A restore test
  restores into **the same country's** environment, never another's.
- **A restore into another country's deployment** is refused at start when the restored database
  holds a live tenant outside that deployment's markets (section 6, the market check). Even when
  it starts, the encrypted tenant data does not unwrap without the original key-encryption key
  (section 5): a deployment's KEK is not the other's. Treat such a restore as a data incident.

## 5. The key-encryption key per deployment

Each tenant's data key is wrapped by the deployment's key-encryption key (KEK), stored in
`tenant_data_key` (ADR 0060 D11, `docs/operations/tenant-data-keys.md`).

- Each deployment has its own pair: `FINAXIS_DATA_KEYS_KEK_ID` (1 to 32 lower-case letters or
  digits, for example `ke1` or `tz1`) and `FINAXIS_DATA_KEYS_KEK` (base64 of exactly 32 bytes). Both
  are required in production and have no default there.
- Generate the KEK in, and keep it in, that country's secret store. **Never copy a KEK to another
  country's deployment.** Owner to confirm who holds each KEK and how it is escrowed (O9).
- Rotation follows `docs/operations/tenant-data-keys.md` ("KEK rotation"). A retired KEK stays
  listed as `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>` until the re-wrap reports nothing
  remaining.

Each deployment also has its own document store and bucket (`FINAXIS_DOCUMENTS_*`,
`docs/operations/coolify-deployment.md`), in the country where its data must stay. Documents are
encrypted by the application under keys sealed by that deployment's tenant data keys, so a bucket
copied elsewhere does not open. Documents are not scanned for malware (follow-up #725).

## 6. Start-up checks

Three checks run at every start. The market and binding checks are in `regulatory`'s
`DeploymentTenantStartupCheck` (a bean, because no property can compare stored tenants with
configuration). The bootstrap identity check is in `iam`'s `BootstrapIdentityStartupCheck` (#477, see
"The bootstrap identity check" below). They run after the database migrations, before the web server
and the message listeners start.

| Property | Environment variable | Default | What it checks |
| --- | --- | --- | --- |
| `finaxis.deployment.market-check` | `FINAXIS_DEPLOYMENT_MARKET_CHECK` | `FAIL` | A tenant whose country is outside `FINAXIS_DEPLOYMENT_MARKETS` |
| `finaxis.deployment.binding-check` | `FINAXIS_DEPLOYMENT_BINDING_CHECK` | `WARN` | An `ACTIVE` or `SUSPENDED` tenant with no regulatory binding in force |
| `finaxis.security.bootstrap-identity-check` | `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK` | `FAIL` in `production`, `OFF` elsewhere | An `ACTIVE` membership of `local.admin` or `local.checker` in any organisation |

Each property takes `FAIL`, `WARN` or `OFF`. `OFF` does not check. With both halves of
`DeploymentTenantStartupCheck` `OFF`, that bean reads nothing, and with its property `OFF` neither
does `BootstrapIdentityStartupCheck`.

### The market check

- **Live tenants refuse the start.** A tenant in `PROVISIONING`, `ACTIVE`, `SUSPENDED` or
  `DEPROVISIONING` whose country is not in the markets refuses the start under `FAIL`. Under `WARN`
  the same line is logged at `ERROR` and the application starts.
- **Other tenants only warn.** A tenant in `DRAFT`, `PENDING_APPROVAL`, `REJECTED`, `DEPROVISIONED`
  or `ARCHIVED` is logged at `WARN` in every mode but `OFF`. A draft cannot go live outside the
  markets (ADR 0060 D8: create, amend, submit and approval re-check them). A terminated tenant is
  never served, and its retained data is a residency question for the operator, not a reason to
  refuse the start (owner decision O1 and O11, option A).
- The `PLATFORM` organisation (`ZZ`) is always exempt.

Example line (illustrative; the counts and ids are the deployment's). It is the message
`DeploymentTenantStartupCheck` builds, wrapped here for the page. Under `FAIL` it is the text of the
refusal; under `WARN` it is logged at `ERROR`:

```text
2 live tenant(s) are outside finaxis.deployment.markets [KE]: TZ ACTIVE: 2; first ids <uuid>,
<uuid>. This database holds tenants of another country, or the deployment does not serve their
market; see docs/operations/country-deployments.md, "Start-up checks".
finaxis.deployment.market-check=WARN or OFF overrides this check.
```

### The binding check

- An `ACTIVE` or `SUSPENDED` tenant is **unbound** when no `organisation_regulatory_binding` row in
  status `ACTIVE` or `ENDED` has an effective window containing the tenant's current business date.
  A tenant with no business-date row is unbound.
- The default is `WARN`. The reason is operational: a tenant can be bound only through the platform
  binding route on a running application (section 7), so a `FAIL` default would stop the very
  application that hosts that route, and would stop every new deployment before its first tenant is
  bound. Raising the default to `FAIL` is a later dated amendment to ADR 0060 Q13, made once every
  tenant is bound (owner to confirm, O2).

### The database-error refusal

If the check cannot read the tenants, it refuses the start under that half's `FAIL` (it cannot show
that the database belongs to this deployment) and logs at `WARN` otherwise. The refusal names the
exception's class name only, never its text (owner decision O10, option A). Fix the database
connection, or set the property to `WARN` or `OFF` to start without the check.

### The bootstrap identity check

- `V3` and `V4` seed `local.admin` and `local.checker` with `ACTIVE` memberships in `FINAXIS-LOCAL`,
  and `V23` made both full tenant administrators. While either holds an `ACTIVE` membership in any
  organisation (`PLATFORM` included), the `production` profile refuses the start. Only `ACTIVE`
  counts; the status of the organisation and of the user are ignored on purpose.
- The check cannot see Keycloak. Zero rows from the query below prove the database side only; the
  Keycloak accounts must be disabled or removed by an operator, and the per-environment evidence
  records both facts (accounting readiness condition 1 stays open until then).
- A new production database refuses its first start (section 7, step 4). An existing production
  deployment refuses on the upgrade until each identity is revoked, suspended or deprovisioned with
  its tenant, or it sets `WARN` with the owner's signed waiver.
- A database error while reading refuses the start under `FAIL`, naming the exception class only.

```sql
SELECT id, organisation_id, user_id
FROM public.user_organisation_membership
WHERE membership_status = 'ACTIVE'
  AND user_id IN ('11111111-1111-1111-1111-111111111111',
                  'dddddddd-dddd-dddd-dddd-dddddddddd01')
ORDER BY organisation_id, user_id;
```

Zero rows: no bootstrap identity holds an `ACTIVE` membership. A line of the form `local.admin in
organisation <uuid>` names the organisation to act on. Set `WARN` or `OFF` only with the owner's
decision recorded; never `OFF` in production.

### The lines and what to do

Each line names the property and its override, the served markets, the counts per country and
status, and up to ten organisation ids. It never names a tenant code, a display or legal name, a
registration number, an email or a URL. The ids are safe to act on: look each up with the query
below.

| Line says | Meaning | Operator action |
| --- | --- | --- |
| Live tenant(s) outside the markets, `FAIL` refusal | Wrong database, or the deployment does not serve that market | Fix `FINAXIS_DEPLOYMENT_MARKETS` if it is wrong. If the database holds another country's tenant, stop: this is the wrong deployment or the wrong database. Do **not** set `OFF` in production. |
| Warned tenant(s) outside the markets | A draft, rejected, deprovisioned or archived tenant of another country | Decide, with the owner, where its retained data lives. The start is not refused. |
| Active or suspended tenant(s) with no binding in force | A tenant the operator has not bound, or whose binding has ended | Bind it (section 7), then a second person approves it. |
| Could not read the tenants (`FAIL` refusal) | A database or connection error at start | Fix the connection; the message names the exception class only. |
| N bootstrap identity membership(s) are ACTIVE (`FAIL` refusal) | `local.admin` or `local.checker` holds an `ACTIVE` membership | Revoke or suspend it, or deprovision the tenant (step 7); disable the Keycloak account. Do not set `OFF`. |
| Could not read the bootstrap identities' memberships | A database or connection error at start | Fix the connection; the message names the exception class only. |

To list the tenants for your own eyes, run this as a read-only role (the application's role can
read these tables; so can a reporting role). It shows ids, codes and statuses, and no names:

```sql
SELECT o.id, o.tenant_code, o.country_code, o.status
FROM organisation o
WHERE o.id <> '00000000-0000-0000-0000-000000000000'
ORDER BY o.country_code, o.status, o.id;
```

To list the unbound tenants of the binding check:

```sql
SELECT o.id, o.tenant_code, o.status
FROM organisation o
LEFT JOIN business_date b ON b.organisation_id = o.id
WHERE o.id <> '00000000-0000-0000-0000-000000000000'
  AND o.status IN ('ACTIVE', 'SUSPENDED')
  AND NOT EXISTS (
    SELECT 1 FROM organisation_regulatory_binding r
    WHERE r.organisation_id = o.id
      AND r.status IN ('ACTIVE', 'ENDED')
      AND b.current_business_date IS NOT NULL
      AND r.effective_from <= b.current_business_date
      AND (r.effective_to IS NULL OR r.effective_to >= b.current_business_date)
  )
ORDER BY o.id;
```

## 7. Onboarding a country

Ordered steps. Provisioning the in-country infrastructure (section 2) is out of scope here.

1. **Provision** the in-country infrastructure: database, Redis, Keycloak, secret store,
   backups, and the telemetry destinations of section 3.
2. **Set the variables** of `docs/operations/coolify-deployment.md` ("Required environment
   variables"): `FINAXIS_DEPLOYMENT_MARKETS` (one country, for example `TZ`), the KEK pair of
   section 5, the database roles (`FINAXIS_DATABASE_APP_ROLE`, the datasource and Flyway users, see
   "Database roles" there), the Keycloak issuer, the ledger-cursor and active-organisation secrets,
   `FINAXIS_SMS_PROVIDER` (`NONE` until a provider adapter exists),
   `FINAXIS_API_IDEMPOTENCY_FINGERPRINT_SECRET` and the three check modes.
3. **Create the administrators' accounts.** In Keycloak, create two dedicated accounts for two
   different people, with multi-factor authentication. Read each `sub` from that person's own access
   token, not from an email address or username.
4. **First start.** Keep the instance off public ingress until step 7 is done: until then
   `local.admin` is a full tenant administrator (`V23`) with a known bootstrap identity. Every new
   production database holds `local.admin` and `local.checker` with `ACTIVE` memberships (`V3`,
   `V4`), so set `FINAXIS_SECURITY_BOOTSTRAP_IDENTITY_CHECK=WARN` for this first start, in **every**
   new deployment. The bootstrap tenant `FINAXIS-LOCAL` (`V3`) is a live `KE` tenant in every
   database. `V67` binds it to `KE-SASRA-NWDT` (ADR 0060 Q17), so the binding check passes for it
   and the only open question is its market (decision G). In a deployment that does **not** serve
   `KE`, set `FINAXIS_DEPLOYMENT_MARKET_CHECK=WARN` as well. In the same start set
   `FINAXIS_SECURITY_FIRST_PLATFORM_ADMINISTRATORS_SUBJECTS` to the two subjects, comma-separated,
   with the same value on every container
   (`docs/security/production-hardening.md`, "First platform administrators"). Each check line is
   logged at `ERROR`, the application starts, and a `WARN` line names the created user ids.
5. **Compare the subjects.** Run this query and have a second person compare each subject with the
   one in that person's token. **Nobody signs in before this.** If one is wrong, restart with only
   the right subjects named. Clearing the setting withdraws nothing, and neither does a refused
   value; with no right subject to name, the database owner ends the grant in SQL. A withdrawn
   subject cannot be named again, so a person withdrawn by mistake needs a new Keycloak account.

   ```sql
   SELECT u.id, l.subject, u.status, m.membership_status
   FROM public.user_role_assignment a
   JOIN public.user_account u ON u.id = a.user_id
   JOIN public.user_organisation_membership m
     ON m.user_id = a.user_id AND m.organisation_id = a.organisation_id
   LEFT JOIN public.keycloak_identity_link l
     ON l.user_id = u.id AND l.unlinked_at IS NULL
   WHERE a.role_id = '50000000-0000-0000-0000-000000000001' AND a.status = 'ACTIVE'
   ORDER BY u.id;
   ```

6. **Both people sign in**, select the `PLATFORM` organisation and then make one request with the
   returned context, for example `GET /api/v1/auth/me`. Selecting alone leaves the account
   `INVITED`; the first request in the selected organisation makes it `ACTIVE`. Run the query again:
   both read `ACTIVE`. **Do not change the setting before they do**, or an `INVITED` person is
   withdrawn. Each then sets a display name (`PATCH /api/v1/platform/users/{id}`).
7. **Retire the bootstrap identities.** Deprovision `FINAXIS-LOCAL` through
   `POST /api/v1/platform/tenants/{tenant_id}/deprovision` (a non-blank `reason`; requires
   `tenant.deprovision` in the platform organisation). It ends in `DEPROVISIONED`, a warned status,
   so the market check then only warns about it. Then deactivate both bootstrap users
   (`POST /api/v1/platform/users/{id}/deactivate` with a `reason`) and disable or remove their
   Keycloak accounts.
8. **Restart with the defaults.** Run the bootstrap identity query of section 6 and confirm that it
   returns no rows. In a non-`KE` deployment, confirm that `FINAXIS-LOCAL` reads `DEPROVISIONED`
   (first query of section 6). Then remove
   `FINAXIS_SECURITY_FIRST_PLATFORM_ADMINISTRATORS_SUBJECTS` and the `WARN` overrides, restart, and
   record the query result and the state of the two Keycloak accounts
   (`docs/architecture/accounting-readiness-report.md`, G2). Leave
   `FINAXIS_DEPLOYMENT_BINDING_CHECK` at `WARN` until every tenant is bound.

9. **Create and approve each tenant** as `docs/operations/tenant-provisioning.md` describes. A
   tenant's draft names its regulatory pack, and that pack's binding is pending until the tenant is
   approved; approval then binds the tenant from its opening business date. A draft for a market the
   deployment does not serve is refused (`regulatory.market_not_deployed`, 422). Submission or
   approval with no pending binding is refused `regulatory.binding_required`.
10. **Bind each tenant that is not yet bound.** A tenant created in step 9 is bound at its approval,
   so this step applies only to a tenant that predates #512 or is otherwise unbound (the binding
   check of section 6 lists them). An initial binding has no date and starts on the tenant's
   business date at approval. Two distinct platform people are needed:
   - **request** it: `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` with the pack
     code. Requires `regulatory_binding.request` and `regulatory_pack.view` in the platform
     organisation;
   - **approve** it: `POST
     /api/v1/platform/tenants/{tenant_id}/regulatory-bindings/{binding_id}/approve` (the path
     names the tenant and the binding). Requires `regulatory_binding.approve` and
     `regulatory_pack.view` in the platform organisation. The approver is never the requester, so
     the person who requested the binding cannot approve it.
11. **Confirm.** Every live tenant is bound (the binding query of section 6 returns no rows), and
   the start-up lines for the deployment name no out-of-market live tenant. The smoke checks to run
   against a deployment are **owner to confirm** (O9). The script `scripts/local-smoke.sh` is
   written for a local database, and this runbook does not define a production smoke set.

**Recovery: no administrator can sign in.** If every platform administrator is suspended or
deactivated in the application, set the variable to the subject of a **new** dedicated account and
restart, then repeat steps 5 and 6. An account disabled only in Keycloak still counts; see the
limits in `docs/security/production-hardening.md`, "First platform administrators".

**Fiscal years (#522).** A new fiscal year follows the `financial_year_start` of the tenant's
regulatory pack. Tanzanian tenants are January to December (a first or transition year may be
shorter; a transition year starts the day after the year before it, and no year can be added behind
a short first year). Kenyan tenants may use any layout until a verified value is published, and a
year created before then is not judged again.

## 8. Upgrades and rollback

- **One country at a time.** Upgrade a deployment, check it, then the next. Never upgrade two
  countries in one step, because a shared change would hide which one broke.
- **Migrations are forward-only** (`V1` onwards, one file per change). A rollback is a
  **redeploy of the previous image** against the migrated database. Never run a down-migration.
- **The checks run on every start**, so a bad variable or a stray tenant stops the upgrade rather
  than a tenant. Set `FINAXIS_DEPLOYMENT_MARKETS` before the upgrade to the release that has `V65`
  (`docs/operations/coolify-deployment.md`).

## 9. The annual segregation test (SASRA 4.2.k)

The suite is `src/test/kotlin/com/finaxis/platform/segregation`. It runs in `qualityGate`. For each
tenant-scoped route it calls the route as tenant A with tenant B's identifiers and fails on any
cross-tenant read, write or data in a response. It also proves the per-tenant data keys unusable
across tenants and the auth routes segregated, and it writes a report. Its own check is a planted
leak: a test controller that reads and writes another tenant's branch, which the engine must flag,
together with defects of the other kinds the oracles judge (a server error, an unfiltered list).

**What to run.** On the release commit, run the three classes:

```text
./gradlew test --tests '*TenantSegregationSuiteTests*' \
  --tests '*AuthRouteSegregationTests*' \
  --tests '*DataKeySegregationTests*'
```

Or take the CI artifact of that commit's run: the `tenant-segregation-report-shard-<n>` artifact.
Only the shard that ran the suite has files in it, and the artifact step keeps it 90 days. The
report is written to `build/reports/tenant-segregation/` as `segregation-report.md` and
`segregation-report.json`.

**What to file.** The `segregation-report.md`, `segregation-report.json` and the JUnit XML of the
same run (`build/test-results/test/TEST-*Segregation*.xml`, which CI's artifact also carries), with
the release commit identified. The suite's results at the time of writing are in
`docs/database/regulatory-erd.md`, "Results recorded by the sweep"; this runbook does not repeat
them.

**What the report proves.**

- Every MVC route the application exposes, by path and method, is either tried as tenant A against
  tenant B's identifiers or listed in the report with the reason it is not (the not-exercised and
  context-only entries). The oracles are described in the ERD ("As built (#514)"). The report
  names the counts by scope and probe kind.
- A server error (`5xx`) from any probe is a finding, never a refusal: the handler failed, and
  that says nothing about whether it looked up the id (the ERD's "As built (#514)", decision L).
- Every collection with an optional identifier filter is also listed unfiltered as tenant A
  (decision M), so a filter set to one of A's ids cannot hide another tenant's rows.
- Tenant B's rows in every `public` table with an `organisation_id` column are unchanged by the
  sweep. `DIGEST_EXEMPT_TABLES` is empty at this commit, so no table is exempt; that holds only
  while the registry stays empty.

**What it does not prove.**

- Stores reached only by jobs (the proof sweep, the retention job, the data-key maintenance job)
  are outside the HTTP attack surface. The report says so.
- Infrastructure endpoints (RFC 9728, actuator) are not MVC routes and are not in the inventory.
- A `REFUSED_IDENTICALLY` probe, a `4xx` identical to the unknown-id answer, does not prove the
  lookup ran unless the refusal is one the suite recognises as a lookup (the ERD's "Known limits").
- Report routes that refuse without a fiscal period are judged, unfiltered, with A's own period as
  their scope: a tenant predicate missing from such a report's aggregate is hidden wherever that
  period holds no row of B's (the ERD's "Known limits").
- Tenant tables with no seeded row are listed, each with its reason, in `UNSEEDED_TENANT_TABLES`.
- The data-key probes cover the four classes that use the cipher, pinned by name.
- The two data-key defects the suite found are fixed by the pull request below this one
  ("fix(settings): mask a stored sensitive row and map an unreadable envelope (#505)"), which
  merges first; the suite asserts the fixed behaviour (the ERD's "Known limits").
- The database is the only store the suite can see. Infrastructure outside the application (the
  database's own role grants, the network, the backup chain) is not tested here.

## 10. Owner review

The following are the owner's to confirm before this runbook is relied on for SASRA's annual test
(acceptance criterion 3 of #514). Each is a statement the code cannot establish. Short form below;
the full wording, options and recommendations are in `docs/database/regulatory-erd.md`, "As built
(#514)", "Owner questions". The label says what is built.

- **O1. Which tenants refuse the start.** (A) Live statuses refuse, the rest warn (**recommended,
  built**). (B) Every tenant but `PLATFORM`. (C) `ACTIVE` only.
- **O2. The binding check's default.** (A) `WARN` now, `FAIL` by a later dated amendment to ADR 0060
  Q13 (**recommended, built**; the amendment was confirmed on 2026-12-23). (B) `FAIL` now.
- **O3. The bootstrap tenant in a non-`KE` deployment.** (A) No exemption; a first start under
  `WARN`, then deprovision (**recommended, built**; section 7, steps 4 and 7). (B) Exempt
  `FINAXIS-LOCAL` by id. (C) A migration that deprovisions it everywhere.
- **O4. Ids in the start-up lines.** (A) Up to ten organisation ids (**recommended, built**).
  (B) Counts and codes only.
- **O5. One market per production deployment.** (A) A runbook rule (**recommended, built**).
  (B) The `production` profile refuses a list of more than one market.
- **O6. Store coverage.** (A) Routes, the B-untouched digest and the table ratchet (**recommended,
  built**). (B) A reflective store-port probe. (C) A jOOQ listener asserting the tenant predicate.
  (D) PostgreSQL row-level security (a later epic).
- **O7. The report's home.** (A) A CI build artifact (**recommended, built**). (B) Committed under
  `docs/` per release. (C) A platform route.
- **O8. CI retention.** (A) 90 days, the annual report taken from the release commit's run or
  regenerated from its tag (**recommended, built**). (B) Longer retention, or a release asset.
- **O9. The operational facts** (hosting of Sentry, OTLP and the mail provider; backup retention and
  restore cadence; KEK custody and escrow; Keycloak realms; the SASRA 4.2.k, 12.3.4 and PDPA 2022
  readings). (A) The owner records each fact before reliance (**recommended**; not done: carried to
  go-live on 2026-12-23). (B) Rely on the markers in this runbook as they stand (not recommended).
- **O10. A database error at start under `FAIL`.** (A) Refuse (**recommended, built**). (B) Log and
  start.
- **O11. Terminated tenants outside the markets.** (A) Warn at every start (**recommended, built**).
  (B) Refuse until their data moves. (C) Ignore.
- **O12. Real leaks the sweep finds.** (A) Fix in this PR. (B) Fix in a separate PR stacked below
  this one (**recommended, built**). The two data-key defects are fixed by the pull request below
  this one, which merges first; confirmed by the owner on 2026-12-23.
- **O13. How the first platform administrators of a new country deployment are created.**
  (A) A one-time bootstrap SQL script, as `V3` does for the tenant. (B) A break-glass seeder, as
  `LocalPlatformSmokeMembershipSeeder` does under the `local` profile, extended to production.
  (C) Keycloak-first provisioning with a one-time, audited platform grant (recommended then; not
  built). **Decided by the owner on 2026-12-23: a start-up setting creates the first platform
  administrators. Built (#719): section 7, steps 3 to 8.**
