# Regulatory foundation readiness report (#515)

The go/no-go gate of epic #501 (E0): the market packs, the tenant binding, the `RegulatoryPolicy`
port, the configuration change log, authority limits and the per-tenant data keys. It re-reads
[ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md) and
[the regulatory schema](../database/regulatory-erd.md) against the built migrations and code, and
says, criterion by criterion, what the evidence proves and where it stops. It mirrors
[the accounting readiness report](accounting-readiness-report.md).

## Amended decision (2026-12-23, recorded by #527)

**GO for product work**, with go-live conditions. On 2026-12-23 the owner signed the seeded
values off, confirmed the as-built choices listed below and, the same day, settled the three
remaining items of condition 2:

- **#511 O2, confirmed:** version 1 of all four packs stays in force from 2026-01-01.
- **#511 O5, carried to go-live:** **nobody has checked** that GN 675 and LN 82 are unamended for
  the seeded figures, or that LN 82 had commenced by 2026-01-01. No attestation is given. The
  check is a go-live condition.
- **#514 O9, carried to go-live:** the runbook's operating facts (hosting, backups, key custody,
  Keycloak realms, the SASRA and data-protection readings) are **not confirmed**; the runbook
  still marks them "owner to confirm". Recording them is a go-live condition.

This closes condition 2. **This is not a go-live approval**; the go-live conditions are in
[the accounting readiness report](accounting-readiness-report.md#e1-go-live-conditions).

**Signed off.** The owner's sheet of 21 rows (version 1 of the four packs and `V66`'s weekend; a
language row covers two parameters), each marked correct, with the two identity citations (ISO 4217,
IANA) accepted unread (ADR 0060 Q15, amended). The sheet says the regulations were read as first
made: **later amendments have not been checked**.

**Confirmed as built:**

- #511: O1 (the identity pair), O2 (the start date), O3, O4 and O6 to O8 (O4 asks only for the
  issue's wording to follow ADR 0060).
- #507: its eight questions ([ERD](../database/regulatory-erd.md), "As built (#507)").
- #508: O1 to O8 (ERD open items 7 to 14).
- #512: O1 to O10, and a `PROVISIONING` tenant counted as a draft. #513: O1 to O14.
- #514: O1 to O8 and O10 to O12.
- ADR 0060 open items A and B (option a), the Q13 amendment (B, C, G) and the Q15 amendment.
- `V67` binds the bootstrap tenant in a production database too.

**Not covered:** O13 (decided as a start-up setting, built by #719); the decisions of #504, #505
and #506 and the planning questions of #509 and #510, which follow-up 5 does not list.

**The other conditions below.** 1 (the gate on `main`): met for `4aa8064a` by tree equality with the
green head of #740, which the owner accepted as evidence. 3 (every live tenant bound,
`binding-check=FAIL`): carried as a go-live condition. 4: met. 5 (the segregation report filed):
**still open**, it has not been filed. Follow-up 18 (the one-off digest comparison) **was not run**;
`RegulatoryPackSeedPolicyIntegrationTests` reads the seeded packs through the content check in CI.

## Amended decision (2026-12-20, after the follow-up pull requests)

The stack of #679-#693 is merged (the squash commits `55811fa`, `8c74415` and `e43197c` are on
`main`), and two follow-up pull requests answer the follow-ups below: Group A,
kevogaba/finaxis-platform#696 (items 2, 8, 9, 12, 13, 14, 15), and Group B, kevogaba/finaxis-platform#697 (items 3, 4, 11
and a targeted part of 16, with `V66`-`V68`). This section re-issues the verdict; the original
verdict is kept below as "Decision (original)", and the matrix rows and limits it cites are
amended in place where a fact changed.

**Still NOT YET GO, on one condition only: the owner's sign-off (original condition 2).** Every
condition an engineer can meet is met or narrowed:

| Original condition | Now |
| --- | --- |
| 1. The stack merges and the gate passes on `main` | **Merged.** The per-pull-request gates were green. CI does not run `qualityGate` on a push to `main`; its push workflows passed except the Gradle dependency-submission job. The full gate was run locally on the tree of #696 and of kevogaba/finaxis-platform#697 (see "Verified at"), which is `main` plus each change. A run on `main` itself is still the owner's to read after the last merge |
| 2. The owner signs off what only the owner can | **Open, and now the only blocker.** Nothing in either pull request signs off a value: `V66` adds a policy choice (`ADR 0060 Q16`), not a legal source |
| 3. Every live tenant is bound before a product posts | **Narrowed.** `V67` binds the bootstrap `FINAXIS-LOCAL` to `KE-SASRA-NWDT` (ADR 0060 Q17), so the local profile route answers 200 and `scripts/local-smoke.sh` no longer leaves a `PENDING` request. Any other existing tenant is still bound by an operator, and `finaxis.deployment.binding-check` still defaults to `WARN` |
| 4. The first product consumer replaces the calendar's stand-in | **Met for the calendar.** A bound tenant's calendar reads its pack's market and its weekend (ADR 0060 Q16); the stand-in stays only for a tenant with no binding or no business date and for a pack whose version has no `weekend_days` |
| 5. The segregation report is filed | **Open**, unchanged (an owner decision, #514 O7) |

What changed in the evidence, row by row:

- **Criterion 2.** Each pack now has a version 2 from 2027-01-01: version 1's 36 values copied
  and one `weekend_days` row added per pack (Saturday and Sunday, cited `ADR 0060 Q16`), which is
  40 parameter rows (12, 12, 5 and 11), 72 change rows and a stored digest for each version
  (`V66`, `RegulatoryPackSeedV2`). `V66` is fail-safe: if a pack already holds another version or
  a bound tenant's business date has reached 2027-01-01, it logs a warning and changes nothing
  (`docs/operations/regulatory-weekend-seed.md`), and the weekend is then proposed through the
  platform routes with a future date.
- **Criterion 3.** The bootstrap tenant is bound (`V67`); every other existing tenant is not.
- **Criterion 4.** The calendar is the first consumer of `RegulatoryPolicy` outside
  `regulatory`; no product module posts through it yet. #696 also tightened the rule that only the
  caller builds a regulatory actor (`RegulatoryActorRuleTests`).
- **Criterion 5.** A new tenant's initial and default settings are recorded (#696).
- **Pack lifecycle (limit 7).** Prevented, not detected: from `V68` the application role cannot
  update a version's lifecycle columns, and approval, supersession and the other lifecycle acts go
  through two `SECURITY DEFINER` functions that refuse any other transition (ADR 0060 Q18, which
  addresses ADR 0024). What stays: the role can still insert a version whole (the INSERT is not
  narrowed to the draft columns), the table owner and a superuser are not bound, and a
  compromised application role can still call the functions, whose validations are the guard.
- **Criterion 9.** Documentation is a Gradle input of `test` (#696), so a documentation change
  re-runs the tests that read it.

The calibration is the same as before: this is a reading of the merged and changed code plus the
tests that ran in the local gates named under "Verified at", not a legal review of any pack value
and not a run on a production-like database. Two residual facts the owner should know:

1. **`V67` also binds the bootstrap tenant in a production database**, because `V3` creates the
   tenant everywhere and the migration matches its fixed identifier. A bound tenant's business
   date counts towards its pack's current date (Q2), and a bound bootstrap tenant no longer shows
   up in the binding check's warning, so the accounting report's bootstrap-identities condition
   still stands on its own. A deployment guard is a small follow-up if the owner wants one.
2. **A dated limit.** Until 2027-01-01 the weekend in force for every pack is the stand-in's
   Saturday and Sunday, which is also version 2's value, so nothing changes on that day.

## Decision (original)

**NOT YET GO.** E0 is built and, on what could be read, matches its design; it becomes **GO, with
the conditions below**, once conditions 1 and 2 hold. No product module may read
`RegulatoryPolicy` to post before then.

1. **The stack merges and the gate passes on `main`.** Pull requests kevogaba/finaxis-platform#679
   to #692 are open drafts. They merge bottom-up (#691, the fix of two production defects in #505's
   data-key path that #514's suite found, before #692), CI on #692 is re-run (its "Tests (2/3)"
   failed on an HTTP 429 from Maven Central, not on code), and `./gradlew qualityGate` passes on
   `main` after the last merge.
2. **The owner signs off what only the owner can.** The per-value seed of `V64` (#511, PR #688; ERD
   "As built (#511)", O1, O2, O5), the Q15 amendment for the two identity values classed
   `PENDING_O1` in `RegulatoryPackSeedV1`, the Q13 amendment of 2026-12-19 (ADR open items A and B,
   built with option a), and the owner questions listed under "Follow-ups".
3. **Every live tenant is bound before a product posts for it.** The migration binds no existing
   tenant (Q6) and `finaxis.deployment.binding-check` defaults to `WARN`. An operator binds each,
   the bootstrap `FINAXIS-LOCAL` included, through
   `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings`, and a deployment that hosts
   products sets the binding check to `FAIL`.
4. **The first product consumer replaces the calendar's stand-in.** `lifecycle`'s calendar reads
   the market from `organisation.country_code` and the weekend from code (criterion 4).
5. **The segregation report of the run on `main` is filed.** The `build/reports/tenant-segregation`
   artifact of the CI run after the last merge is attached to #515, or kept wherever #514's
   owner question O7 decides, before the 90-day retention expires.

No defect found here blocks the design. Two pre-existing defects outside E0 were found while
verifying (the rate-limit switch and an OpenAPI parameter); they are follow-ups, not E0 conditions.

| Verified at | |
| --- | --- |
| Branch | `claude/e0-515-readiness-gate`, on `claude/e0-514-country-deployments` at `62359a7` |
| Date | 2026-12-20 |
| Migrations | `V59`-`V65` (`V59__regulatory_pack_schema.sql` … `V65__organisation_regulatory_binding.sql`); amended: `V66`-`V68` (kevogaba/finaxis-platform#697) |
| Amendment | 2026-12-20, branch `claude/e0-followups-group-b`, on `claude/e0-followups-group-a` (kevogaba/finaxis-platform#696) on `main` at `e43197c`. `./gradlew qualityGate --no-build-cache` passed locally on the squashed tree (BUILD SUCCESSFUL in 27m 34s; the next change to this report is wording only, so the doc-reading tests were re-run). A first run was killed with the Gradle daemon under memory pressure, and the second one found a pinned `V65` in `ApplicationRoleMigrationTests`, now `V68` |
| `./gradlew qualityGate` | **Not run by this gate** (no Gradle allowed). CI Quality Gate passed on #679-#690; #691 in progress; #692 failed on a Maven 429 (environmental) |
| Database | **Not run by this gate**. The schema tests named below run on PostgreSQL in CI |
| Owner sign-off | 2026-12-23 (see the amended decision) |

## How it was verified

By reading, not by running. Each migration `V59`-`V65` was compared clause by clause with the ERD's
column and constraint tables (columns, CHECKs, exclusion constraints, indexes, grants, permission
ids, kinds, scopes, risks and view requirements). Each criterion's call sites were found in the
source and the tests that pin them were read. CI results were read with read-only `gh api`. The
segregation results are those recorded by the suite's last run in the ERD ("Results recorded by
the sweep"), not a run made here. Nothing in this report was executed by its author: a statement
"a test proves X" means the test asserts X and CI reports it green on the named pull request.

## Verification matrix

### 1. ADR 0060 and the ERD match the built schema

| Item | Evidence | Result |
| --- | --- | --- |
| Ten tables | `V59` (four), `V60`, `V61`, `V62` (two), `V63`, `V65`; ERD table definitions | Match |
| Sixteen permission codes `42000000-…001`-`…016` | `V59`-`V65` seeds; ERD "Permissions"; `PermissionCatalogueMetadataTests` | Match: 113 codes, 112 `ACTIVE` |
| Narrowed grants | `NarrowedTablePrivileges`, `ApplicationRolePrivilegesTests` | Match ERD per table |
| Exclusion constraints | `ex_authority_limit_no_overlap` (`V63`), `ex_organisation_regulatory_binding_in_force` (`V65`) | Match |
| Status text | ADR "Status", D13, "What could not be verified", "Implementation notes"; ERD intro, migration table, permission table | **Drift**, fixed by dated amendments in this change |

**Status: MET** (after the status-text amendments). **Limit:** a reading comparison; a mismatch
that only a running database would show (a constraint name truncated by PostgreSQL, a privilege
inherited unexpectedly) is caught by the schema tests in CI, not by this report.

### 2. The packs are approved, cited and in force

| Item | Evidence | Result |
| --- | --- | --- |
| Four packs, not three (Q10 amends D2) | `V64`: `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT`, `KE-SASRA-NWDT` | Seeded |
| Version 1 `APPROVED` from 2026-01-01 | `V64`; `RegulatoryPackSeedMigrationIntegrationTests` | Seeded and tested |
| Every value cited | `regulatory_parameter` CHECKs (`V59`); `RegulatoryPackSeedDocumentationTests` | Enforced |
| 36 parameters, 60 change rows | `V64` (11, 11, 4, 10) | Seeded |
| Version 2 adds `weekend_days` (Q16) | `V66`; `RegulatoryPackSeedV2DefinitionTests`, `RegulatoryPackSeedV2MigrationIntegrationTests`, `RegulatoryPackSeedPolicyIntegrationTests` | Seeded from 2027-01-01 and tested; a policy choice, not a legal source |
| Owner's per-value sign-off | The owner's value sheet, 2026-12-23 | Signed off; later amendments not checked (go-live condition) |
| Identity pair `market_currency`, `market_timezone` | Classed `OWNER_ACCEPTED_STANDARD` in `RegulatoryPackSeedV1`, citing ISO 4217 and IANA | Accepted; Q15 amended 2026-12-23 |

**Status: MET** (2026-12-23). **Limit:** the seed and
its citations are checked for shape and presence, never for legal truth. `KE-SASRA-DT` carries no
prudential figure (LN 95 was not read), and no figure was re-verified against a primary text by this
gate. The epic body still says three packs; ADR 0060 and the ERD are the authority.

### 3. One binding in force per tenant; an undeployed market is refused

| Item | Evidence | Result |
| --- | --- | --- |
| Draft and amend refuse an undeployed market | `OrganisationProvisioningService.createDraft`/`amendDraft` → `RegulatoryBindingRules.requireDeployed` (`regulatory.market_not_deployed`, 422) | Built |
| Re-checked at submit, approval and change | `TenantDraftBindingService`, `TenantBindingChangeService` | Built |
| Approval needs a binding | `regulatory.binding_required`; `TenantApprovalBindingIntegrationTests` | Built |
| At most one in force | `ex_organisation_regulatory_binding_in_force`; `OrganisationRegulatoryBindingSchemaIntegrationTests` | Built |
| Start-up market check | `DeploymentTenantStartupCheck` (`finaxis.deployment.market-check`, default `FAIL`); `DeploymentTenantStartupCheckTests`, `...IntegrationTests` | Built |
| Start-up binding check | `finaxis.deployment.binding-check`, default **`WARN`** | Built, warns only |
| Production names its markets | `application-production.yaml`: `${FINAXIS_DEPLOYMENT_MARKETS}`, no default; `DeploymentMarketsPropertiesTests` | Built |

**Status: MET WITH CONDITION** (condition 3, narrowed by `V67`). **Limit:** "exactly one" holds
for tenants approved after `V65` and for `FINAXIS-LOCAL`, which `V67` binds to `KE-SASRA-NWDT`
(ADR 0060 Q17; the smoke script now asserts the 200 profile and leaves no request). Any other
existing tenant has none until an operator binds it, and the default only warns.

### 4. `RegulatoryPolicy` is the only path to a market rule

| Item | Evidence | Result |
| --- | --- | --- |
| Outside `regulatory`, only the base package and `regulatory.application.policy` | `RegulatoryPolicyBoundaryRuleTests` rule 1 (ArchUnit, planted fixture) | Enforced |
| Only `PolicySnapshots` builds a `PolicySnapshot` | rule 2 | Enforced |
| No country or pack code literal in `src/main` outside `regulatory` | `MarketCodeLiteralRuleTests` (source-text scan, not ArchUnit) | Enforced, with blind spots |
| Content verified before use | first-load digest check; daily `regulatory-content-check` | Built (#510) |
| A consumer reads the policy | `RegulatoryCalendarProfileSource` (`lifecycle`) reads the bound pack's weekend and market through `RegulatoryPolicy` and `TenantRegulatoryBindings.marketOf`; `RegulatoryCalendarProfileSourceTests`, `...IntegrationTests` | **The calendar**; no product module yet |
| Calendar market and weekend | A bound tenant: the pack's market and `weekend_days`. No binding or no business date: `organisation.country_code` (`JooqCalendarTenantFacts`) and `BusinessCalendarDefaults.WEEKEND_DAYS`. A pack version without the key: the stand-in weekend and the pack's market | **Pack for a bound tenant**; stand-in otherwise |

**Status: MET** (condition 4 met for the calendar). **Limit:** the rules prove what a module may
*depend on*, not what it *does*. The literal scan misses lowercase codes, enums, string templates,
escapes, YAML and some declaration shapes (its KDoc lists them), and nothing forbids branching on
`organisation.country_code` read from the database. The only market rule in code today is the
calendar's weekend, which a pack carries from 2027-01-01 (version 2); before that day, and for an
unbound tenant, the stand-in's Saturday and Sunday applies. #696 added a rule that only the
caller builds a regulatory actor.

### 5. Every in-scope configuration write records old and new values

| Kind | Recorder | Test |
| --- | --- | --- |
| Tenant settings | `TenantSettingsService.recordSettingChange` | `TenantSettingsConfigurationChangeIntegrationTests` |
| GL accounts | `GlAccountChangeRecorder` | `GlAccountConfigurationChangeIntegrationTests` |
| Posting rules | `PostingRuleChangeRecorder` | `PostingRuleConfigurationChangeIntegrationTests` |
| Pack versions (and the `V64` seed) | `PackVersionChangeRows` | `PackVersionChangeRowIntegrationTests`, `RegulatoryPackSeedMigrationIntegrationTests` |
| Bindings | `RegulatoryBindingChangeRows` | `TenantDraftBindingServiceIntegrationTests`, `TenantBindingChangeServiceIntegrationTests` |
| Authority limits | `AuthorityLimitChangeRecorder` | `AuthorityLimitServiceIntegrationTests`, `AuthorityLimitDecisionIntegrationTests` |
| Holidays and closures | `BusinessCalendarChangeRecorder` | `MarketHolidayServiceIntegrationTests`, `BusinessCalendarClosureServiceIntegrationTests` |

The port is `ConfigurationChangeRecorder` (`common/audit/ConfigurationChange.kt`), implemented by
`ConfigurationChangeService` with `MANDATORY` propagation, so a row commits or rolls back with
its write; the table is append-only
(`V60`, `SELECT, INSERT`); the read is `GET /api/v1/tenant/configuration-changes` under
`config_change.view` (`ConfigurationChangeApiIntegrationTests`,
`ConfigurationChangeStoreAccessRuleTests`).

**Status: MET.** The gap recorded earlier is closed by #696: a new tenant's initial settings
are recorded at draft creation and its platform defaults at approval
(`OrganisationProvisioningInitialSettingsTests`, `TenantProvisioningConfigurationChangeIntegrationTests`).
**Limit:** coverage is by call site, so a new configuration writer that forgets the recorder is not caught by any rule. Whether a
tenant can read the rows written under the `PLATFORM` organisation (packs, holidays) is #507's
owner question O5 and was not verified here. `configuration_change` has no retention.

### 6. Authority limits refuse an over-limit act

| Item | Evidence | Result |
| --- | --- | --- |
| Port and resolution | `common/authority/AuthorityLimits.kt`, implemented by `iam`; `AuthorityLimitResolverIntegrationTests`, `JooqAuthorityLimitResolutionIntegrationTests` | Built |
| Manual-journal approval | `ManualJournalService` → `AuthorityLimitGuard.requireWithinLimit` (`JOURNAL_APPROVE`) | Built |
| Reversal | `JournalReversalService` → same guard (`JOURNAL_REVERSE`) | Built |
| Refusal | 403 `accounting.authority_limit_exceeded`, `DENIED` row with `operationClass` only | Built |
| Cases | `AuthorityLimitAdoptionIntegrationTests` (11 approval, 5 reversal: none, over, within, equal, user over role, highest role, branch, functional amount, replay) | Tested |
| Routes and schema | `AuthorityLimitControllerIntegrationTests`, `AuthorityLimitSchemaIntegrationTests`, `AuthorityLimitRuleTests` | Tested |

**Status: MET.** **Limit:** limits are opt-in per tenant (no limit, no refusal, Q11) and cover
the two adopting acts only; a product's own approval must call the guard.

### 7. Per-tenant data keys and the segregation suite

| Item | Evidence | Result |
| --- | --- | --- |
| Key per tenant and version | `V61`; `TenantDataKeyService`, `AesGcmTenantDataCipher` (`common/datakeys`) | Built |
| Created at approval, backfilled | `TenantDataKeyMaintenance` (job `tenant-data-key-maintenance`) | Built |
| Rotation, re-key, destroy, KEK re-wrap | `TenantDataRekeyService`, platform routes; `docs/operations/tenant-data-keys.md` | Built |
| Suite | `segregation.TenantSegregationSuiteTests`, `DataKeySegregationTests`, `AuthRouteSegregationTests`, `RouteInventoryRuleTests` and others (13 classes, 91 tests) | Built |
| Recorded run | 0 production findings; 227 routes (166 tenant, 61 platform); 329 probes; 61/61 platform routes 403; 12 planted findings detected | Recorded in the ERD |
| Report | `build/reports/tenant-segregation`, a CI artifact kept 90 days | Generated, **not filed** |
| Data-key path defects the suite found (a sensitive row served in clear; an unreadable
envelope answered `500`) | PR #691 (in this checkout, with its Spring integration tests) | **Not merged** |

**Status: MET WITH CONDITION** (conditions 1 and 5). **Limit:** the numbers are one recorded run,
not re-run here. The suite probes the routes and tables it inventories (15 tables were unseeded); it
proves no leak through those, not the absence of every leak. Sensitive settings are the cipher's
only adopter and are dormant until a sensitive key exists. Key rotation is single-actor (#505
decision F).

### 8. A tenant can read its regulatory profile

| Item | Evidence | Result |
| --- | --- | --- |
| Route | `GET /api/v1/tenant/regulatory-profile`, `TenantRegulatoryProfileController`, `regulatory_policy.view` | Built |
| Shape | market, pack (code, name, regulator, licence class), version and dates, languages, parameters with citations | Built |
| Unbound tenant | 409 `regulatory.binding_missing` | Built |
| Tests | `TenantRegulatoryProfileApiIntegrationTests`, `RegulatoryProfileQueryServiceIntegrationTests` | Tested |

**Status: MET.** **Limit:** answers only for a bound tenant (criterion 3).

### 9. `./gradlew qualityGate` passes on `main`

**Status: OWNER ACTION** (condition 1). Original reading: nothing was merged. The gate passed in
CI on each of #679-#690; #691 was in progress and #692 failed on an environmental 429 at the time
of reading. #691 and #692 were pushed without a completed local `./gradlew qualityGate` (the
machine restarted during the runs), which CLAUDE.md requires before a push; CI is their only gate
evidence. **Limit:** green on each branch says nothing about `main` after the merges.

**Amended 2026-12-20.** The stack is merged. The full `./gradlew qualityGate --no-build-cache`
then passed locally on the tree of #696 (`main` plus Group A, 28 min) and of Group B (`main` plus Groups A and B, 27 min 34 s), and CI
was green on #696's head, so the merged code has now been through the whole gate, which the
original reading could not say. **Limit:** CI runs no `qualityGate` on a push to `main`, and its
Gradle dependency-submission job failed there; a run on `main` after the last merge remains the
owner's to read.

**Amended 2026-12-23.** `main` at `4aa8064a` has the same tree as the head of pull request #740,
whose CI `Quality Gate` passed. The owner accepted that as gate evidence for `main`.

## Known limits

Amended 2026-12-20: each limit says what the follow-up pull requests changed.

1. No product module consumes `RegulatoryPolicy`; criterion 4 is proven structurally only, and
   the calendar is the one consumer (amended: it reads the pack since `V66`; and since E1
   `accounting` reads it too, for the financial-year start, the reserve minimum and the required
   classification schemes).
2. *(Replaced.)* The calendar reads the bound pack's market and weekend (Q16). It keeps the
   country-and-Saturday-Sunday stand-in for a tenant with no binding or no business date and for a
   pack version without `weekend_days`, which is every version until 2027-01-01.
3. Existing tenants other than `FINAXIS-LOCAL` are unbound, and the default binding check only
   warns (amended: `V67` binds `FINAXIS-LOCAL`).
4. `KE-SASRA-DT` holds no prudential figure; LN 95 was not read.
5. The configuration change log has no retention.
6. The tenant-segregation report is an expiring CI artifact, not a filed record.
7. *(Replaced.)* The pack-version lifecycle residual is prevented, not detected (`V68`, Q18). What
   remains: the application role can insert a version whole, the owner and a superuser are not
   bound, and the two lifecycle functions' validations are the only guard against a compromised
   application role that calls them.
8. *(Narrowed.)* Test packs, holidays and bound fixture tenants still accumulate in a context's
   shared test database by design (reserved markets and years, assertions narrowed to their own
   ids), and tenants bound to a seeded pack move its current date with no reader today. The one
   interaction that could fail a test, the `V66` refusal test, no longer depends on the clock or on
   other classes' rows, and ten `uuidV7` head truncations now take the random tail.
9. *(Closed.)* Documentation is a Gradle input of `test` (#696).
10. A bound tenant's business-date advance takes no pack lock, and a pack-version approval reads
    the bound tenants' dates without one. An advance committing between that read and the
    approval's commit can reach the version's `effective_from` while its predecessor is still in
    force. Closing it needs the lifecycle advance to take the regulatory pack lock, a cross-module
    change; the ERD records it (#512 "Lock order").
11. The one-off pack-content digest comparison the ERD assigns to #515 was not run (no database);
    the first-load check and the daily `regulatory-content-check` stand in.
12. `V66` seeds `weekend_days` only while no pack holds another version and no bound tenant has
    reached 2027-01-01; otherwise it warns and skips (the weekend is proposed through the routes).
13. `V67` binds the bootstrap tenant in a production database as well, and a bound tenant's
    business date counts towards its pack's current date.

## Deferred

The owner questions of the sub-issues (below), maker-checker for key rotation, a retention policy
for `configuration_change`, the platform administrator bootstrap (#514 O13).

## Waived

Nothing is waived by this gate. The bootstrap identities waived in the accounting report remain
that report's condition.

## Follow-ups

Proposed issues; none is filed (the owner decides). Labels are suggestions.

1. **Update epic #501's body to four packs.** The body says three packs; Q10 amended D2 to four.
   ADR 0060 and the ERD are the authority until it is edited. *Labels:* `docs`, `epic`. *Blocks:*
   nothing (E0 hygiene).
2. **Record a configuration change for a new tenant's initial settings.**
   `OrganisationProvisioningService.saveSettings` writes the initial and default settings without
   a `configuration_change` row, so the log of a tenant started after its first edit. The initial
   settings are now recorded when the tenant is created (draft) and the platform default settings
   at approval, each in the same transaction as its write, through `ConfigurationChangeRecorder`.
   *Labels:* `regulatory`, `audit`. *Blocks:* E1.
   Addressed by kevogaba/finaxis-platform#696.
3. **Replace the calendar's weekend and market stand-in with the pack.** Seed `weekend_days` in
   each pack and have `lifecycle`'s calendar read the market and weekend from `RegulatoryPolicy`
   instead of `organisation.country_code` and `BusinessCalendarDefaults.WEEKEND_DAYS`. *Labels:*
   `regulatory`, `lifecycle`. *Blocks:* E1.
   Addressed by kevogaba/finaxis-platform#697 (`V66`; the calendar reads the pack; ADR 0060 Q16).
4. **Bind existing tenants and make the binding check `FAIL` where products run.** Bind
   `FINAXIS-LOCAL` and any live tenant, fix `scripts/local-smoke.sh` so it approves (or withdraws)
   the request it makes, and set `finaxis.deployment.binding-check=FAIL` for product deployments.
   *Labels:* `regulatory`, `operations`. *Blocks:* E1.
   Partly addressed by kevogaba/finaxis-platform#697: `V67` binds `FINAXIS-LOCAL` and the smoke script is fixed (ADR 0060
   Q17); other tenants and `binding-check=FAIL` remain an operator step.
5. **Decide the owner questions of E0.** #511 O1, O2, O5 and the per-value list; #507 O1-O8; #508
   O1-O8 (ERD open items 7-14); #512 O1-O9 (the ERD skips O8: renumber or note it); #513 O1-O14;
   #514 O1-O13; ADR open items A and B; the Q13 and Q15 amendments. *Labels:* `owner-decision`.
   *Blocks:* E1.
6. **Read LN 95 and seed `KE-SASRA-DT`'s prudential figures.** The deposit-taking pack holds only
   languages, currency and time zone. *Labels:* `regulatory`, `legal-review`. *Blocks:* the first
   Kenyan deposit-taking product (E1).
7. **Maker-checker for tenant data-key rotation.** `tenant_data_key.rotate` is `CRITICAL` and
   single-actor (#505 decision F). *Labels:* `security`, `regulatory`. *Blocks:* none before
   sensitive data is stored.
8. **Limit `TenantDataCipher` callers with an ArchUnit rule**, and bound
   `organisationsWithRetiredKeys`, which can starve past 500 tenants. *Labels:* `security`,
   `architecture`. *Blocks:* none.
   Addressed by kevogaba/finaxis-platform#696: the ArchUnit rule is added; the retired-keys bound
   was already in place (`BoundedRotation.windowOffset`).
9. **Sensitive-setting reads that answer 409.** A sensitive settings `GET` may answer 409 when the
   tenant's key is unavailable; decide and document the contract. *Labels:* `api`. *Blocks:* none.
   Addressed by kevogaba/finaxis-platform#696.
10. **Retention for `configuration_change`.** Append-only with no purge; decide a period and a
    deletion path like ADR 0042's. *Labels:* `audit`, `owner-decision`. *Blocks:* none.
11. **Close the pack-lifecycle residual.** Narrow the application role's `UPDATE` on
    `regulatory_pack_version`'s lifecycle columns, or detect the reopen (ERD "The residual").
    *Labels:* `security`, `regulatory`. *Blocks:* E1.
   Addressed by kevogaba/finaxis-platform#697 (`V68`, ADR 0060 Q18): prevented, with the residual in limit 7.
12. **Make `docs/` an input of the `test` task.** Add `inputs.files(fileTree("docs"))` so the
    tests that read documentation (at least eight classes, among them
    `RegulatoryPackSeedDocumentationTests`, `RegulatoryParameterCatalogConsistencyTests`,
    `PermissionViewGapReportTests`, `BianModuleMappingTests` and
    `ApiVersioningArchitectureTest`) re-run on a doc change. *Labels:* `build`. *Blocks:* none.
   Addressed by kevogaba/finaxis-platform#696.
13. **`FINAXIS_RATE_LIMIT_ENABLED=false` stops the application from starting.**
    `RateLimitConfiguration` is conditional on `finaxis.rate-limit.enabled`, but
    `SecurityConfiguration` injects `RateLimitFilter` unconditionally, while
    `docs/architecture/rate-limiting.md` and `docs/architecture/audit-logging.md` describe the
    switch as working. Make the injection optional or remove the switch. *Labels:* `bug`.
    *Blocks:* none (pre-existing).
   Addressed by kevogaba/finaxis-platform#696.
14. **`ExchangeRateController`'s list filters lack `@ParameterObject`.** The `@ModelAttribute`
    filters are published as one object parameter in OpenAPI. *Labels:* `bug`, `api`. *Blocks:*
    none (pre-existing).
   Addressed by kevogaba/finaxis-platform#696.
15. **Tighten `ReadGateRules`' regulatory caller rule.** #513's regulatory `actorId` rule is weaker
    than the foundation caller rule; align it. *Labels:* `architecture`. *Blocks:* none.
   Addressed by kevogaba/finaxis-platform#696.
16. **Test-database hygiene.** Test packs and holidays accumulate in the shared database, bound
    fixture tenants move a seeded pack's current date, and some older tests truncate `uuidV7`
    values. *Labels:* `test`. *Blocks:* none.
   Partly addressed by kevogaba/finaxis-platform#697: the clock-dependent `V66` test and the `uuidV7` truncations are fixed;
   the by-design accumulation is deferred (owner-connection cleanup is large and easy to get
   half-clean).
17. **Platform administrator bootstrap (#514 O13).** *Labels:* `owner-decision`, `operations`.
    *Blocks:* the first production deployment.
    Addressed by #719: a start-up setting (`docs/security/production-hardening.md`, "First platform
    administrators").
18. **Run the pack-content digest comparison on `main`.** After the merge, run the one-off
    comparison the ERD assigns to #515 against a migrated database. *Labels:* `verification`.
    *Blocks:* E1.
19. **File the segregation report.** Decide the report's home (#514 O7) and attach the artifact of
    the run on `main`. *Labels:* `owner-decision`, `compliance`. *Blocks:* none.

## Acceptance criteria of #515

- [x] ADR 0060 and the ERD re-read against `V59`-`V65`; drift fixed by dated amendments, and the
      implementation notes recorded in ADR 0060.
- [x] Each of the nine completion criteria of #501 given a status, its evidence and its limit.
- [x] Every completion criterion of #501 ticked with evidence: 1, 2, 5, 6 and 8 MET; 3, 4 and 7
      MET WITH CONDITION (conditions 3, 4, 1 and 5); 9 as condition 1 above.
- [x] Known limits and follow-ups recorded; no issue filed.
- [ ] `./gradlew qualityGate` passes on `main` (condition 1; run locally on the follow-up trees,
      not on `main` itself).
- [x] The owner's sign-offs (condition 2, 2026-12-23; the amendment check and the runbook facts
      are carried as go-live conditions).
- [x] GO recorded (2026-12-23, by #527).
