# E0.9 (#507): Business Calendar, Market Holidays And Tenant Closures Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Give every tenant the business calendar both regulators expect (SASRA 4.1.13.a): market
public holidays kept by the platform, tenant and branch closures approved by a second person, every
change recorded in the configuration change log, and a `BusinessCalendar` port that answers
`isBusinessDay`, `nextBusinessDay` and `previousBusinessDay` per tenant and branch, for the due
dates and value dates later epics compute.

**Architecture:** One migration, `V62`, transcribes the ERD's two `#507` tables
(`market_public_holiday`, global; `business_calendar_closure`, tenant or branch) with narrowed
grants and seeds the four calendar permissions (`42000000-…-007` to `…010`). Everything else
lives in the `lifecycle` module (ADR 0060 D13): a pure `BusinessDayRule` in `lifecycle.domain`, jOOQ
stores, `MarketHolidayService` (platform, single-step, Q7), `BusinessCalendarClosureService`
(tenant, `V53`/`V56`'s request-and-approval shape, Q8), the `BusinessCalendar` port in the module's
API package, implemented by `BusinessCalendarService`, and two controllers. The market and the
weekend come from a `CalendarProfileSource` port whose first adapter reads
`organisation.country_code` and a Saturday-Sunday stand-in until #510/#512 give the tenant's pack.
The business date keeps advancing daily and nothing here touches it (signed off, ADR 0060 "Also
signed off").

**Tech Stack:** Kotlin, Java 25, Spring Boot Web MVC, jOOQ (generated from the migrations),
PostgreSQL 18 via Testcontainers (`SharedTestContainers`), JUnit 5 and kotlin.test, MockMvc.

**Spec (read all three; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D1 (global data, platform writes), D13
  (the calendar is `lifecycle`'s), W4 (configuration change recording), Q4 (a global write is
  recorded under the `PLATFORM` organisation), Q7 (holiday status and citation, single-step), Q8
  (cancelling an approved closure), "Also signed off" (the business date keeps advancing).
- `docs/database/regulatory-erd.md`: "Column definitions for the #507 tables", "Writing a change
  row (#504)", "Permissions: the `42000000-…` block" (rows `…007`-`…010` and the note on
  `market_holiday.manage`), "Database privileges, summary".
- Issue #507 (`gh api repos/kevogaba/finaxis-platform/issues/507 --jq .body`). **ADR 0060 and the
  ERD win where they differ** (list below).

### Where ADR 0060 / the ERD differ from the issue (the ADR/ERD wins)

1. **Permissions.** The issue names `calendar.view`, `calendar.manage` (TENANT) and
   `market_holiday.manage` (PLATFORM). The ERD's plan is four codes: `market_holiday.manage`
   (`…007`, PLATFORM), `business_calendar.view` (`…008`), `business_calendar.propose` (`…009`)
   and `business_calendar.approve` (`…010`), all TENANT except the first. A maker-checker needs
   two mutation codes, so `calendar.manage` could not carry it.
2. **Market holidays are not maker-checker** (Q7, option A): `status` (`ACTIVE`, `CANCELLED`) and
   `source_citation`, single-step platform writes. The issue's "maker-checker on market holidays"
   is option B, not chosen.
3. **Closures can be cancelled** after approval (Q8): by a `business_calendar.approve` holder who
   did not propose it, before the date, with a reason.

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. Schema exactly as the ERD, no transition log and no FSM infrastructure.** The two tables,
  their columns and constraint names are the ERD's, with the definitions written out in Task 1.
  The closure's edges (below) are enforced by guarded `UPDATE … WHERE status = '<from>'` in the
  store, by the CHECKs and by the service; the record of each act is the row's decision columns,
  one audit row and the configuration change rows. This is `V53`/`V56`'s shape, which has no log.
  Alternative: a `TransitionDefinition` with a `business_calendar_closure_transition_log` table
  (a table the ERD does not have, for four edges a CHECK already pins).
- **B. Closure edges and who may take them.**

  | Edge | Permission | Who | Extra rule |
  | --- | --- | --- | --- |
  | (none) → `PENDING` (propose) | `business_calendar.propose` | anyone holding it | date after the business date |
  | `PENDING` → `APPROVED` | `business_calendar.approve` | not the proposer | date after the business date |
  | `PENDING` → `REJECTED` | `business_calendar.approve` | not the proposer | reason 1-500 |
  | `PENDING` → `WITHDRAWN` | `business_calendar.propose` | the proposer only | none |
  | `APPROVED` → `CANCELLED` | `business_calendar.approve` | not the proposer (Q8) | date after the business date, reason 1-500 |

  The approver of a closure may cancel it (Q8 excludes only the proposer). A holiday has two acts:
  `ACTIVE` → `CANCELLED` and a rename while `ACTIVE`, both under `market_holiday.manage`.
- **C. Permissions follow the ERD plan.** `market_holiday.manage` requires `business_calendar.view`
  (a TENANT view; the `V22` rule asks only that it be a `VIEW`), so a platform holder needs the view
  in the platform organisation, which `PLATFORM_SUPER_ADMIN` has because it holds every code (V23).
  Grants by V23's rule: `PLATFORM_SUPER_ADMIN` all four; every tenant's seeded `TENANT_ADMIN` and
  the bootstrap `local-admin` the three TENANT codes; **no non-admin bundle** (ERD: "No non-admin
  seeded bundle gets any E0 code"), so `OrganisationBootstrapDefaults` is unchanged (TENANT_ADMIN
  is derived from `grant_scope`). All four are `LOW`/`MEDIUM`, so
  `HighRiskOperationAuditCoverageTests` is unaffected. Alternative: the ERD's fallback, a PLATFORM
  `market_holiday.view`, which takes `…011` and shifts #508's planned ids.
- **D. Market and weekend come from a stand-in port.** `CalendarProfileSource.profileOf(org,
  branch)` returns `CalendarProfile(marketCode, weekendDays)`. The first adapter,
  `JooqCalendarProfileSource`, reads `organisation.country_code` as the market (the ADR's
  assumption: a tenant's country does not change while it has a binding, and #512's market guard
  makes the binding's pack market equal it) and `BusinessCalendarDefaults.WEEKEND_DAYS =
  {SATURDAY, SUNDAY}`. When #510's `PolicySnapshot` and #512's binding exist, a new adapter reads
  the pack's `market_code` and `weekend_days`; no caller changes. Alternatives: read
  `regulatory_parameter` from `lifecycle` now (a cross-module read with no binding to pick the
  pack); a tenant setting or an application property for the weekend (a second home for a value the
  pack owns, D5).
- **E. Port semantics.** `isBusinessDay(org, branch, d)` is false when `d`'s day of week is a
  weekend day, or an `ACTIVE` holiday of the tenant's market falls on `d`, or an `APPROVED`
  tenant-wide closure does, or (when `branch` is given) an `APPROVED` closure of that branch does.
  `branch = null` means the tenant as a whole: tenant-wide closures only, never any branch's.
  `nextBusinessDay` is the first business day **strictly after** `d`, `previousBusinessDay` the
  last one **strictly before** `d`; a consumer wanting "on or after" asks `isBusinessDay` first.
  The port applies no `BusinessDayConvention` (#506 decision I named it; the first consumer that
  needs `MODIFIED_FOLLOWING` builds it on these three calls). A branch not in the organisation is
  a `ResourceNotFoundException`. Alternative: "on or after" semantics (ambiguous for a due date that
  must move off its own day).
- **F. Bounded search.** One read per call loads every non-business date in the window `(d,
  d + 370]` (or `[d - 370, d)`): holidays and closures in two indexed range queries, then
  `BusinessDayRule` walks the window in memory. No business day in 370 days is a `ConflictException`
  `lifecycle.business_calendar_no_business_day` (409): only data (a year of closures, six weekend
  days with a year of holidays) can cause it. A date within 370 days of `LocalDate.MIN`/`MAX` is an
  `IllegalArgumentException` (programming error). Alternative: a query per day (up to 370 round
  trips) or an unbounded loop.
- **G. Time zones.** Every date is a calendar date: the port never computes "today" and converts
  nothing. A holiday's date is the market's local date; a closure's date is the tenant's business
  calendar date (the organisation's zone, `BusinessDateCalendar`); a branch's own `timezone` is
  ignored, as it is for the business date.
- **H. Closure dates are in the future.** `closure_date` must be strictly after the tenant's
  current business date at propose, approve and cancel (Q8's "before the date"), so an approval or
  a cancellation never changes a day already reached. Approve and cancel lock the closure row
  `FOR UPDATE`, then the business date `FOR SHARE` (`BusinessDateStore.lockCurrentForPosting`), so
  an advance cannot pass the date between the check and the commit; propose reads it plainly (a
  proposal changes no calendar). A tenant with no business date is refused
  `lifecycle.business_calendar_business_date_missing` (409). Alternative: on or after the business
  date (a closure of the day being worked).
- **I. Holiday dates are in the future everywhere.** Create and cancel require `holiday_date` after
  `max(UTC today + 1 day, the greatest current business date of any tenant whose country_code is
  the market)`: UTC + 1 is on or after every zone's local today (offsets are at most +14 h), and the
  business-date term is Q2's rule, so no tenant's past is rewritten. Rename is allowed at any date
  while `ACTIVE` (a name moves no due date). Alternative: no date rule (a back-dated holiday would
  change the answer for days already past).
- **J. Market code.** An ISO 3166-1 alpha-2 code from `Locale.getISOCountries()`, never `ZZ` (the
  `PLATFORM` organisation's): `lifecycle.market_holiday_market_invalid` (422). Alternative: only
  markets with a `regulatory_pack` (couples `lifecycle` to `regulatory` before #510).
- **K. Target-aware closures (ADR 0030 points 5 and 6).** Propose: a branch closure needs
  `requireBranchPermission(branch)`, a tenant-wide one `requireTenantPermission`. Decisions
  (approve, reject, withdraw, cancel) name only a closure id, so they use the authorised combined
  lookup: `mutationBranchVisibility(code)` first, then the row; a tenant-wide closure needs
  `AllBranches`, a branch closure `canSee(branchId)`; an unknown id and a row the caller may not
  touch are the same 403, and 404 is answered only to an `AllBranches` holder. Reads use
  `branchVisibility(business_calendar.view)`: a branch-scoped holder sees its branches' closures and
  every tenant-wide closure (they close its branches too). Tenant GET routes carry no
  `@PreAuthorize`; mutation routes carry the mutation code's (the `BranchController` pattern).
- **L. Audit rows hold no values; change rows hold them.** One audit row per act, severity
  `MEDIUM`, metadata only `status`, `scope` (`TENANT`/`BRANCH`) or `marketCode`, plus
  `reasonLength` where a reason was given: no date, name, citation or reason. The
  configuration change rows (#504 recorder, in the act's transaction) carry the values: a proposal
  and a holiday's creation as `ADD` rows, every later act as `MODIFY` rows. Reasons (`reason`,
  `decision_reason`, `cancellation_reason`) are never recorded ("Writing a change row": "Never
  recorded: reasons"), nor actor or audit columns. A holiday's rows are under the `PLATFORM`
  organisation (Q4). `approved_by` is set only on the `APPROVE` rows (#504 decision E).
- **M. Refusals of the second-person rules are audited `DENIED`** through
  `AuditService.recordIndependently` before they are raised (the caller's transaction rolls back):
  self-decision and not-the-proposer, as `SelfAccessGuard` does.
- **N. No new meter, no property, no job.** Nothing here is alertable, and no consumer calls the
  port yet; the business-date advance is unchanged.

## Global Constraints

- **Base.** Branch `claude/e0-507-business-calendar` in worktree `/home/user/finaxis-e0-507`,
  stacked on #506 (`5382155`). Before Task 1: `ls src/main/resources/db/migration | sort -V | tail
  -1` shows `V61__tenant_data_keys.sql`, and `SELECT id FROM permission WHERE id::text LIKE
  '42000000-%'` would return `…001`-`…006`
  (`RegulatoryPackPermissionsIntegrationTests` pins it).
  If not, stop and report.
- **One migration:** `src/main/resources/db/migration/V62__business_calendar.sql`, one
  transaction, `SET LOCAL lock_timeout = '5s'`, `CREATE TABLE` without `IF NOT EXISTS` (V43's
  precedent), pre- and post-conditions in-file, not idempotent except its permission section
  (`ON CONFLICT DO NOTHING`, re-run by its migration test). No trigger. Never edit `V1`-`V61`.
- **Permission ids and metadata (fixed):**

  | Id | Code | Kind | Scope | Risk | Requires | Module code |
  | --- | --- | --- | --- | --- | --- | --- |
  | `42000000-0000-0000-0000-000000000007` | `market_holiday.manage` | `MUTATION` | `PLATFORM` | `MEDIUM` | `business_calendar.view` | `lifecycle` |
  | `42000000-0000-0000-0000-000000000008` | `business_calendar.view` | `VIEW` | `TENANT` | `LOW` | | `lifecycle` |
  | `42000000-0000-0000-0000-000000000009` | `business_calendar.propose` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | `lifecycle` |
  | `42000000-0000-0000-0000-000000000010` | `business_calendar.approve` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | `lifecycle` |

- **Catalogue after `V62`:** 107 codes (24 `VIEW`, 3 `CONTEXT`, 80 `MUTATION`; 21 `PLATFORM`, 86
  `TENANT`), 106 `ACTIVE`.
- **Package layout (main and test):** port `com.finaxis.platform.lifecycle.BusinessCalendar`
  (module API, beside `PermissionGuard`); domain `com.finaxis.platform.lifecycle.domain`
  (`BusinessCalendarModel.kt`); application `com.finaxis.platform.lifecycle.application.calendar`;
  stores `com.finaxis.platform.lifecycle.adapter.outbound.persistence`; web
  `com.finaxis.platform.lifecycle.adapter.inbound.web`. `lifecycle`'s `allowedDependencies` already
  hold `common::application`, `common::audit`, `common::context`, `common::id`,
  `common::web-api` and `common::web-idempotency`: change nothing there.
- **Routes** (`ApiPaths.Routes` gains `PLATFORM_MARKET_HOLIDAYS = "$PLATFORM/market-holidays"` and
  `BUSINESS_CALENDAR = "$TENANT/business-calendar"`, with their absolute `ApiPaths` twins):

  | Method and path (under `/api/v1`) | Service gate | Body | Answer |
  | --- | --- | --- | --- |
  | `GET /platform/market-holidays?market_code&from&to&status&page&size` | `business_calendar.view` (platform org) | | `200` page |
  | `GET /platform/market-holidays/{holiday_id}` | same | | `200` |
  | `POST /platform/market-holidays` | `market_holiday.manage` | `{market_code, holiday_date, name, source_citation}` | `201` |
  | `PATCH /platform/market-holidays/{holiday_id}` | `market_holiday.manage` | `{name}` | `200` |
  | `POST /platform/market-holidays/{holiday_id}/cancel` | `market_holiday.manage` | none | `200` |
  | `GET /tenant/business-calendar/holidays?from&to&page&size` | `business_calendar.view` anywhere in the tenant | | `200` page, `ACTIVE`, tenant's market |
  | `GET /tenant/business-calendar/closures?branch_id&status&from&to&page&size` | `business_calendar.view`, target-aware | | `200` page |
  | `GET /tenant/business-calendar/closures/{closure_id}` | same | | `200` |
  | `POST /tenant/business-calendar/closures` | `business_calendar.propose` (branch or tenant) | `{branch_id?, closure_date, reason}` | `201` |
  | `POST /tenant/business-calendar/closures/{closure_id}/approve` | `business_calendar.approve` | none | `200` |
  | `POST /tenant/business-calendar/closures/{closure_id}/reject` | `business_calendar.approve` | `{reason}` | `200` |
  | `POST /tenant/business-calendar/closures/{closure_id}/withdraw` | `business_calendar.propose` | none | `200` |
  | `POST /tenant/business-calendar/closures/{closure_id}/cancel` | `business_calendar.approve` | `{reason}` | `200` |

  Every mutation is `@IdempotentMutation(scope = PLATFORM|TENANT)` with the default transaction
  mode (lifecycle's boundary). Lists are ordered by date ascending then id, `page` default 0, `size`
  default 25 (`requireValidPage`). `from`/`to` are inclusive `dd-MM-yyyy` query parameters parsed
  strictly with `ApiDateFormats.DATE` (an ISO date is a 400 `invalid_parameter`, the accounting
  `parseQueryDate` rule, re-written in lifecycle's web package as `parseCalendarQueryDate`); `to`
  before `from` is a 400 `invalid_parameter`. JSON is `snake_case`; dates `dd-MM-yyyy`
  (`@field:JsonFormat(pattern = "dd-MM-yyyy")`), instants ISO-8601 offset.
- **Error codes** (all in `BusinessCalendarErrors`, `lifecycle.application.calendar`):

  | Code | Exception (status) |
  | --- | --- |
  | `lifecycle.business_calendar_no_business_day` | `ConflictException` (409) |
  | `lifecycle.business_calendar_business_date_missing` | `ConflictException` (409) |
  | `lifecycle.business_calendar_closure_date_not_future` | `InvalidOperationException` (422) |
  | `lifecycle.business_calendar_closure_pending_exists` | `ConflictException` (409) |
  | `lifecycle.business_calendar_closure_already_approved` | `ConflictException` (409) |
  | `lifecycle.business_calendar_closure_not_pending` | `ConflictException` (409) |
  | `lifecycle.business_calendar_closure_not_approved` | `ConflictException` (409) |
  | `lifecycle.business_calendar_closure_self_decision` | `ForbiddenOperationException` (403) |
  | `lifecycle.business_calendar_closure_not_proposer` | `ForbiddenOperationException` (403) |
  | `lifecycle.business_calendar_reason_required` | `InvalidOperationException` (422) |
  | `lifecycle.business_calendar_reason_too_long` | `InvalidOperationException` (422) |
  | `lifecycle.market_holiday_market_invalid` | `InvalidOperationException` (422) |
  | `lifecycle.market_holiday_text_invalid` | `InvalidOperationException` (422) |
  | `lifecycle.market_holiday_date_not_future` | `InvalidOperationException` (422) |
  | `lifecycle.market_holiday_exists` | `ConflictException` (409) |
  | `lifecycle.market_holiday_not_active` | `ConflictException` (409) |

  A closure or holiday not found is `ResourceNotFoundException()` (404, default code); a branch
  not in the organisation is `ResourceNotFoundException()`. Details never echo a value.
- **Text bounds** (the service is the authority, counting code points as
  `AccountingControls.boundReason` does; DTO `@Size` is a first line only): holiday `name` 1-200,
  `source_citation` 1-500, every reason 1-500, each with one non-whitespace character.
- **Audit actions** (`BusinessCalendarAuditActions`, `lifecycle.domain`):
  `business_calendar.closure_propose`, `.closure_approve`, `.closure_reject`, `.closure_withdraw`,
  `.closure_cancel`; `market_holiday.create`, `market_holiday.rename`, `market_holiday.cancel`.
  Resource types `BUSINESS_CALENDAR_CLOSURE`, `MARKET_PUBLIC_HOLIDAY`. Severity `MEDIUM`.
- **Configuration change rows:** module `lifecycle`; entity types `BUSINESS_CALENDAR_CLOSURE` /
  `MARKET_PUBLIC_HOLIDAY`; tables `business_calendar_closure` / `market_public_holiday`; columns
  recorded, in this order: closure `branch_id` (only when not null), `closure_date`, `status`;
  holiday `market_code`, `holiday_date`, `name`, `source_citation`, `status`.
- **Identifiers:** database defaults read back with `.returning(...)`; no `uuidV7()` in production
  code; tests use `uuidV7()`.
- **Tests:** integration classes use `@Import(PostgresTestConfiguration::class) @SpringBootTest`
  (`@AutoConfigureMockMvc` for routes) and `TenantAdminOrganisationFixture` (its tenants are `KE`,
  zone `Africa/Nairobi`); calls into services that read the request context go through
  `withRequestContext { }`. A tenant in another market is made by updating
  `organisation.country_code` to `TZ` as the owner (`IsolatedPostgresDatabase.ownerDsl`),
  never through the application role.
  A fixture that writes a closure for a date sets the tenant's business date first.
- **Market holidays are global**, and integration classes share one database per context: each
  test class owns its holidays: Task 4 uses markets `MW` and `ZM`; Task 5 uses `KE`/`TZ` in
  2027-2028 and 2031; Task 6 uses `KE`/`TZ` in 2099 and market `UG` for the date rule; Task 8 uses
  2098; Task 9 2097. A test that moves a tenant's business date uses a fresh tenant, and one that
  needs "a market's tenant" sets that fresh tenant's `country_code` to its own market (`UG`,
  `RW`), so no other class sees a market's current date move. Every holiday-list assertion filters
  by its own market or range, so the classes run in any order on any fork.
- **Quality:** zero compiler or Gradle warnings; Detekt zero findings (split rather than suppress);
  KDoc on every public production class and function; lines at most 100. **Do not run
  `./gradlew qualityGate`**: the controller runs it. Run only the focused commands each task names.
- **Commits:** each task commits with a conventional message ending in
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`. The controller squashes
  to one commit, `feat(lifecycle): business calendar, market holidays and closures (#507)`.
- **Out of scope:** skipping closed days in the business-date advance (a later tenant setting); a
  `BusinessDayConvention` adjuster; reading the pack (#510); any consumer of the port; the
  platform's read of `PLATFORM`-organisation change rows (the #504 route is tenant-scoped).

## Review Focus

1. **A branch's closure leaking to the tenant or to another branch** (the port asked with `branch =
   null` must ignore every branch closure; branch A's closure must not close branch B; a
   tenant-wide closure must close every branch). Pinned by `a branch closure closes only its branch
   and a tenant closure closes every branch` (Task 5).
2. **Another market's holiday applied** (a `TZ` holiday closing a `KE` tenant, or a `CANCELLED`
   holiday still closing a day). Pinned by `holidays apply by the tenant's market and only while
   active` (Task 5).
3. **The second-person rule bypassed** (the proposer approving, rejecting or cancelling their own
   closure, through either the service or the route; another person withdrawing it). Pinned by
   `the proposer cannot approve, reject or cancel their own closure` and `only the proposer
   withdraws` (Task 7) and the route's `a maker approving their own closure is a 403 and audited
   DENIED` (Task 9).
4. **A past day changed** (a closure approved or cancelled on or after its date, a holiday created
   or cancelled for a date a tenant of the market has reached). Pinned by `an approval after the
   business date reached the closure is refused` (Task 7) and `a holiday on or before the market's
   current date is refused` (Task 6).
5. **The search running away or failing at a boundary** (a year end, a run of consecutive
   non-business days, no business day at all, a date at `LocalDate.MAX`). Pinned by Task 3's rule
   tests and Task 5's year-end test through the database.

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/resources/db/migration/V62__business_calendar.sql` | 1, 2 | Tables and grants (1); permissions (2) |
| `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt` | 1 | Two narrowed tables |
| `src/test/kotlin/com/finaxis/platform/foundation/{ApplicationRolePrivilegesTests,ApplicationRoleMigrationTests,FoundationApplicationTables}.kt` | 1 | Privileges, `LATEST_VERSION = "62"`, table list |
| `src/test/kotlin/com/finaxis/platform/lifecycle/schema/BusinessCalendarSchemaIntegrationTests.kt` | 1 | Constraints |
| `src/test/kotlin/com/finaxis/platform/foundation/BusinessCalendarPermissionMigrationTests.kt` | 2 | Grants, re-run |
| `src/test/kotlin/com/finaxis/platform/iam/PermissionCatalogueMetadataTests.kt`, `foundation/FoundationSeedDataTests.kt`, `iam/adapter/outbound/persistence/JooqIamPermissionQueriesTests.kt`, `regulatory/schema/RegulatoryPackPermissionsIntegrationTests.kt` | 2 | Catalogue counts and the `42000000` block |
| `src/main/kotlin/com/finaxis/platform/lifecycle/domain/BusinessCalendarModel.kt` | 3 | Statuses, permissions, audit actions, `BusinessDayRule` |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarPorts.kt` | 4 | Store and profile ports, models |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/JooqMarketHolidayStore.kt`, `JooqBusinessCalendarClosureStore.kt`, `JooqCalendarProfileSource.kt` | 4 | jOOQ adapters |
| `src/main/kotlin/com/finaxis/platform/lifecycle/BusinessCalendar.kt` | 5 | The port |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarService.kt` | 5 | Port implementation |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarErrors.kt`, `BusinessCalendarAudit.kt`, `BusinessCalendarChangeRecorder.kt` | 5, 6, 7 | Errors (5), audit and change rows (6, 7) |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/MarketHolidayService.kt` | 6 | Platform holiday acts and reads |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarClosureService.kt` | 7 | Closure acts and reads |
| `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt` | 8, 9 | Two route constants each |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformMarketHolidayController.kt`, `BusinessCalendarController.kt`, `CalendarQueryDates.kt`, `dto/BusinessCalendarApiDtos.kt` | 8, 9 | Routes and DTOs |
| `CLAUDE.md`, ERD, ADR 0060, `docs/api/foundation-api.md`, `docs/security/authorization-model.md`, `docs/architecture/audit-logging.md` | 10 | Documentation |

---

### Task 1: The two tables and their grants (`V62`, first half)

**Files:**
- Create: `src/main/resources/db/migration/V62__business_calendar.sql`
- Modify: `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt`,
  `ApplicationRoleMigrationTests.kt`, `FoundationApplicationTables.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/schema/BusinessCalendarSchemaIntegrationTests.kt`

**Interfaces:**
- Consumes: `V42`'s `${app-role}` placeholder, `branch (organisation_id, id)` unique key.
- Produces: tables `public.market_public_holiday`, `public.business_calendar_closure` and the jOOQ
  classes `MARKET_PUBLIC_HOLIDAY`, `BUSINESS_CALENDAR_CLOSURE` (generated at build) that Task 4
  uses.

- [ ] **Step 1: Write the failing tests.**
  - `ApplicationRoleMigrationTests.LATEST_VERSION = "62"`.
  - `FoundationApplicationTables`: add `"business_calendar_closure"` and
    `"market_public_holiday"` in alphabetical place; KDoc gains "`V62` the business calendar's two
    tables".
  - `ApplicationRolePrivilegesTests`: in `EXPECTED` both tables hold `SELECT, INSERT`; in the
    column-ACL set add both; in `COLUMN_UPDATES`:
    `market_public_holiday` → `name, row_version, status, updated_at, updated_by`;
    `business_calendar_closure` → `cancellation_reason, cancelled_at, cancelled_by, decided_at,
    decided_by, decision_reason, row_version, status, updated_at, updated_by`.
  - `BusinessCalendarSchemaIntegrationTests` (application `DSLContext`, so the inserts run as the
    application role; organisation and head-office branch from `TenantAdminOrganisationFixture`,
    the branch id read from `BRANCH` by organisation). Each refusal asserts the constraint name in
    the `DataIntegrityViolationException` message:

```kotlin
@Test fun `a second active holiday on the same market and date is refused, a cancelled one is not`()
// insert KE 25-12-2027 ACTIVE twice -> uq_market_public_holiday_date;
// update the first to CANCELLED, insert again -> succeeds.
@Test fun `holiday market, name, citation and status are checked`()
// 'ke' -> chk_market_public_holiday_market; '' and 201 chars -> chk_market_public_holiday_name;
// ' ' and 501 chars -> chk_market_public_holiday_citation;
// 'DELETED' -> chk_market_public_holiday_status
@Test fun `the tenant-wide closure has the all-zero branch key and a nil branch id is refused`()
// insert branch_id NULL -> branch_key = 00000000-0000-0000-0000-000000000000;
// branch_id = the all-zero uuid -> chk_business_calendar_closure_branch_not_nil
@Test fun `one pending and one approved closure per scope and date`()
// two PENDING tenant-wide same date -> uq_business_calendar_closure_pending;
// a PENDING for the branch on the same date -> succeeds (different branch_key);
// two APPROVED same scope and date -> uq_business_calendar_closure_approved
@Test fun `the decision, second actor, withdrawal, rejection and cancellation shapes hold`()
// APPROVED with decided_by = proposed_by -> chk_business_calendar_closure_second_actor;
// WITHDRAWN with decided_by <> proposed_by -> chk_business_calendar_closure_withdrawn_by_proposer;
// REJECTED without decision_reason -> chk_business_calendar_closure_decision_reason;
// APPROVED with a decision_reason -> chk_business_calendar_closure_decision_reason;
// PENDING with decided_at -> chk_business_calendar_closure_decision;
// CANCELLED without cancellation_reason -> chk_business_calendar_closure_cancellation;
// CANCELLED with cancelled_by = proposed_by -> chk_business_calendar_closure_cancelled_by_other;
// APPROVED with cancelled_at -> chk_business_calendar_closure_cancellation
@Test fun `a closure names a branch of its own organisation`()
// another tenant's branch -> fk_business_calendar_closure_branch
@Test fun `the application role cannot rewrite who proposed what`()
// UPDATE closure_date / reason / proposed_by, UPDATE holiday_date / market_code / source_citation,
// DELETE either -> DataAccessException with SQLSTATE 42501
```

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests '*BusinessCalendarSchemaIntegrationTests'
  --tests '*ApplicationRolePrivilegesTests' --tests '*ApplicationRoleMigrationTests'`
  Expected: FAIL (no `V62`; jOOQ tables unresolved, latest version `61`).

- [ ] **Step 3: Write the first half of `V62`** (header comment naming #507, ADR 0060 Q7/Q8, the
  ERD sections, "no trigger", "one transaction, 5 s lock timeout", "not idempotent"). Pre-condition
  `DO` block: the app role exists; neither table exists; `V61`'s `tenant_data_key.rotate` is
  `…006`; none of `…007`-`…010` nor the four codes exists; `PLATFORM_SUPER_ADMIN`
  (`50000000-…-001`) exists. Then:

```sql
CREATE TABLE public.market_public_holiday (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    market_code CHAR(2) NOT NULL,
    holiday_date DATE NOT NULL,
    name TEXT NOT NULL,
    source_citation TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_market_public_holiday_guid UNIQUE (guid),
    CONSTRAINT chk_market_public_holiday_market CHECK (market_code ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_market_public_holiday_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_market_public_holiday_citation
        CHECK (char_length(source_citation) BETWEEN 1 AND 500
            AND source_citation ~ '[^[:space:]]'),
    CONSTRAINT chk_market_public_holiday_status CHECK (status IN ('ACTIVE', 'CANCELLED')),
    CONSTRAINT chk_market_public_holiday_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_market_public_holiday_date
    ON public.market_public_holiday (market_code, holiday_date) WHERE status = 'ACTIVE';

CREATE TABLE public.business_calendar_closure (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    branch_id UUID,
    branch_key UUID NOT NULL GENERATED ALWAYS AS
        (COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid)) STORED,
    closure_date DATE NOT NULL,
    reason TEXT NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancellation_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_business_calendar_closure_guid UNIQUE (guid),
    CONSTRAINT uq_business_calendar_closure_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_business_calendar_closure_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_business_calendar_closure_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_business_calendar_closure_branch_not_nil
        CHECK (branch_id IS NULL OR branch_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    CONSTRAINT chk_business_calendar_closure_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'CANCELLED')),
    CONSTRAINT chk_business_calendar_closure_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_business_calendar_closure_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'CANCELLED') OR decided_by <> proposed_by),
    CONSTRAINT chk_business_calendar_closure_cancelled_by_other
        CHECK (status <> 'CANCELLED' OR cancelled_by <> proposed_by),
    CONSTRAINT chk_business_calendar_closure_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_business_calendar_closure_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_business_calendar_closure_reason
        CHECK (char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]'),
    CONSTRAINT chk_business_calendar_closure_cancellation
        CHECK ((status = 'CANCELLED' AND cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL
                AND cancellation_reason IS NOT NULL
                AND char_length(cancellation_reason) BETWEEN 1 AND 500
                AND cancellation_reason ~ '[^[:space:]]')
            OR (status <> 'CANCELLED' AND cancelled_by IS NULL AND cancelled_at IS NULL
                AND cancellation_reason IS NULL)),
    CONSTRAINT chk_business_calendar_closure_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_business_calendar_closure_approved
    ON public.business_calendar_closure (organisation_id, branch_key, closure_date)
    WHERE status = 'APPROVED';
CREATE UNIQUE INDEX uq_business_calendar_closure_pending
    ON public.business_calendar_closure (organisation_id, branch_key, closure_date)
    WHERE status = 'PENDING';
```

  For a `CANCELLED` row `decided_by` stays the approver. `COMMENT ON TABLE` for both (what, which
  decision, never deleted). Grants after `REVOKE ALL`, in a `DO` block with `format('%I',
  app_role)` as `V61` does: `SELECT, INSERT` on both; `UPDATE (status, name, updated_at,
  updated_by, row_version)` on the holiday; `UPDATE (status, decided_by, decided_at,
  decision_reason, cancelled_by, cancelled_at, cancellation_reason, updated_at, updated_by,
  row_version)` on the closure. Post-condition block per table, `V61`'s shape: `SELECT` and
  `INSERT` held; no table-level `UPDATE`, `DELETE`, `TRUNCATE`, `REFERENCES`, `TRIGGER`; the sorted
  updatable column array equals the list above.
  `NarrowedTablePrivileges.TABLES` gains both, commented `// V62 (#507): …`.

- [ ] **Step 4: Run the tests** (same command). Expected: PASS.
- [ ] **Step 5: Commit** `feat(lifecycle): business calendar tables and grants (#507)`.

---

### Task 2: The four calendar permissions (`V62`, second half)

**Files:**
- Modify: `src/main/resources/db/migration/V62__business_calendar.sql` (append)
- Create: `src/test/kotlin/com/finaxis/platform/foundation/BusinessCalendarPermissionMigrationTests.kt`
- Modify: `PermissionCatalogueMetadataTests.kt`, `FoundationSeedDataTests.kt`,
  `JooqIamPermissionQueriesTests.kt`, `RegulatoryPackPermissionsIntegrationTests.kt`

**Interfaces:**
- Produces: the four codes (Global Constraints table), used from Task 3 on.

- [ ] **Step 1: Update the catalogue tests (failing).**
  - `PermissionCatalogueMetadataTests`: `CATALOGUE_SIZE = 107`, `VIEW_COUNT = 24`,
    `MUTATION_COUNT = 80`, `PLATFORM_SCOPE_COUNT = 21`, `TENANT_SCOPE_COUNT = 86`; test names and
    the message become "the live catalogue is 107 codes", "the catalogue holds twenty four views,
    three context and eighty mutations", "twenty one codes are platform scope and eighty six are
    tenant scope"; `PLATFORM_CODES` + `"market_holiday.manage"`; `EXPECTED_REQUIREMENTS` +
    `"market_holiday.manage" to setOf("business_calendar.view")`,
    `"business_calendar.propose" to setOf("business_calendar.view")`,
    `"business_calendar.approve" to setOf("business_calendar.view")` (the `MUTATION_COUNT + 4`
    sum still holds).
  - `FoundationSeedDataTests`: `EXPECTED_CATALOGUE_SIZE = 107`; the tenant-administrator code
    list gains `business_calendar.approve`, `business_calendar.propose`,
    `business_calendar.view` (sorted, after `branch_assignment.view`).
  - `JooqIamPermissionQueriesTests`: `107` total, last page (page 3, size 30) holds `17`,
    `totalItems < 107`, comment "holds 107 codes".
  - `RegulatoryPackPermissionsIntegrationTests`: the `42000000-%` list adds
    `ID_MARKET_HOLIDAY_MANAGE = "…007"`, `ID_CALENDAR_VIEW = "…008"`,
    `ID_CALENDAR_PROPOSE = "…009"`,
    `ID_CALENDAR_APPROVE = "…010"`.
  - `BusinessCalendarPermissionMigrationTests` (copy `ConfigChangePermissionMigrationTests`' shape:
    owner `JdbcTemplate`, seed organisations and roles, run the file from its
    `INSERT INTO permission (` marker):

```kotlin
@Test fun `each code is seeded with its id, kind, scope, risk, module and view`()
// the four rows match the Global Constraints table; each mutation requires exactly
// business_calendar.view; the view requires nothing
@Test
fun `a seeded tenant administrator and the local administrator receive the tenant codes`()
// and not market_holiday.manage
@Test fun `the platform super admin holds all four codes`()
@Test fun `no other seeded role holds a calendar code`()
// a customised TENANT_ADMIN, TENANT_AUDITOR, BRANCH_MANAGER, ACCOUNTING_APPROVER, PLATFORM_SUPPORT
@Test fun `a second run changes nothing`()
```

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests '*PermissionCatalogueMetadataTests'
  --tests '*FoundationSeedDataTests' --tests '*JooqIamPermissionQueriesTests'
  --tests '*RegulatoryPackPermissionsIntegrationTests'
  --tests '*BusinessCalendarPermissionMigrationTests'`. Expected: FAIL (103 codes).

- [ ] **Step 3: Append the permission section to `V62`**, `V60`/`V61`'s statements: four
  `INSERT INTO permission` rows (`status 'ACTIVE'`, names "Manage market holidays", "View the
  business calendar", "Propose business calendar closures", "Approve business calendar closures",
  each description citing ADR 0060 Q7/Q8) `ON CONFLICT DO NOTHING`; three
  `permission_view_requirement` rows; `PLATFORM_SUPER_ADMIN` granted all four; every
  `system_role` `TENANT_ADMIN` outside the platform organisation and `local-admin` of
  `22222222-2222-2222-2222-222222222222` granted the three `TENANT` codes (`V60`'s `WHERE`). Then
  a post-condition block: the four rows as planned; exactly three requirement rows; super admin
  holds four; no tenant administrator lacks one of the three; no system role other than
  `TENANT_ADMIN`, `local-admin`, `PLATFORM_SUPER_ADMIN` holds any.

- [ ] **Step 4: Run the tests** (same command). Expected: PASS.
- [ ] **Step 5: Commit** `feat(lifecycle): business calendar permissions (#507)`.

---

### Task 3: The domain model and the business-day rule

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/domain/BusinessCalendarModel.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/domain/BusinessDayRuleTests.kt`

**Interfaces:**
- Produces:

```kotlin
/** A market holiday's status (ADR 0060 Q7). */
enum class MarketHolidayStatus { ACTIVE, CANCELLED }

/** A closure's status (ADR 0060 Q8; `V62`'s `chk_business_calendar_closure_status`). */
enum class ClosureStatus { PENDING, APPROVED, REJECTED, WITHDRAWN, CANCELLED }

/** The calendar permission codes (`V62`). */
object BusinessCalendarPermissions {
    const val MARKET_HOLIDAY_MANAGE = "market_holiday.manage"
    const val VIEW = "business_calendar.view"
    const val PROPOSE = "business_calendar.propose"
    const val APPROVE = "business_calendar.approve"
}

/** Audit actions and resource types of the calendar (decision L). */
object BusinessCalendarAuditActions {
    const val CLOSURE_PROPOSE = "business_calendar.closure_propose"
    const val CLOSURE_APPROVE = "business_calendar.closure_approve"
    const val CLOSURE_REJECT = "business_calendar.closure_reject"
    const val CLOSURE_WITHDRAW = "business_calendar.closure_withdraw"
    const val CLOSURE_CANCEL = "business_calendar.closure_cancel"
    const val HOLIDAY_CREATE = "market_holiday.create"
    const val HOLIDAY_RENAME = "market_holiday.rename"
    const val HOLIDAY_CANCEL = "market_holiday.cancel"
    const val CLOSURE_RESOURCE = "BUSINESS_CALENDAR_CLOSURE"
    const val HOLIDAY_RESOURCE = "MARKET_PUBLIC_HOLIDAY"
}

/** The stand-in weekend until the pack's `weekend_days` is read (decision D). */
object BusinessCalendarDefaults {
    val WEEKEND_DAYS: Set<DayOfWeek> = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
}

/** Pure business-day arithmetic over a weekend and a set of closed dates (decisions E, F). */
object BusinessDayRule {
    const val SEARCH_HORIZON_DAYS = 370L
    fun isBusinessDay(date: LocalDate, weekend: Set<DayOfWeek>, closed: Set<LocalDate>): Boolean
    /** First business day strictly after [date] within the horizon, or null. */
    fun next(date: LocalDate, weekend: Set<DayOfWeek>, closed: Set<LocalDate>): LocalDate?
    /** Last business day strictly before [date] within the horizon, or null. */
    fun previous(date: LocalDate, weekend: Set<DayOfWeek>, closed: Set<LocalDate>): LocalDate?
    /** The window [next] searches: (date, date + horizon]; refused near MAX. */
    fun forwardWindow(date: LocalDate): ClosedRange<LocalDate>
    /** The window [previous] searches: [date - horizon, date); refused near MIN. */
    fun backwardWindow(date: LocalDate): ClosedRange<LocalDate>
}
```

- [ ] **Step 1: Write the failing tests** (plain JUnit; `SAT_SUN = BusinessCalendarDefaults
  .WEEKEND_DAYS`; dates as `LocalDate.parse("2027-12-24")`). The fixture `kenyaYearEnd` is the set
  {24-12-2027 Fri, 27-12-2027 Mon, 28-12-2027 Tue, 31-12-2027 Fri, 03-01-2028 Mon}:

```kotlin
@Test fun `weekend days and closed dates are not business days`() {
    assertFalse(BusinessDayRule.isBusinessDay(d("2027-12-25"), SAT_SUN, emptySet())) // Saturday
    assertFalse(BusinessDayRule.isBusinessDay(d("2027-12-27"), SAT_SUN, kenyaYearEnd))
    assertTrue(BusinessDayRule.isBusinessDay(d("2027-12-29"), SAT_SUN, kenyaYearEnd))
    assertTrue(BusinessDayRule.isBusinessDay(d("2027-12-25"), emptySet(), emptySet()))
}
@Test fun `next skips a run of consecutive holidays and a weekend`() {
    assertEquals(d("2027-12-29"), BusinessDayRule.next(d("2027-12-23"), SAT_SUN, kenyaYearEnd))
}
@Test fun `next and previous cross the year end`() {
    assertEquals(d("2028-01-04"), BusinessDayRule.next(d("2027-12-30"), SAT_SUN, kenyaYearEnd))
    assertEquals(d("2027-12-30"), BusinessDayRule.previous(d("2028-01-04"), SAT_SUN, kenyaYearEnd))
    assertEquals(d("2027-12-23"), BusinessDayRule.previous(d("2027-12-29"), SAT_SUN, kenyaYearEnd))
}
@Test fun `next and previous are strict even when the date is a business day`() {
    assertEquals(d("2027-12-30"), BusinessDayRule.next(d("2027-12-29"), SAT_SUN, kenyaYearEnd))
    assertEquals(d("2028-02-28"), BusinessDayRule.previous(d("2028-02-29"), SAT_SUN, emptySet()))
}
@Test fun `no business day within the horizon is null, one on its last day is found`() {
    val start = d("2027-01-01")
    val allYear = (1L..370L).map { start.plusDays(it) }.toSet()
    assertNull(BusinessDayRule.next(start, emptySet(), allYear))
    val last = start.plusDays(370)
    assertEquals(last, BusinessDayRule.next(start, emptySet(), allYear - last))
    assertNull(BusinessDayRule.previous(start, DayOfWeek.entries.toSet(), emptySet()))
}
@Test fun `a window that would leave the supported range is refused`() {
    assertFailsWith<IllegalArgumentException> { BusinessDayRule.forwardWindow(LocalDate.MAX) }
    assertFailsWith<IllegalArgumentException> { BusinessDayRule.backwardWindow(LocalDate.MIN) }
    assertEquals(d("2028-01-05")..d("2029-01-08"), BusinessDayRule.forwardWindow(d("2028-01-04")))
}
```

- [ ] **Step 2: Run to fail.** `./gradlew test --tests '*BusinessDayRuleTests'`. Expected: compile
  failure.
- [ ] **Step 3: Implement** `BusinessCalendarModel.kt`. `next`/`previous` walk day by day inside
  the window; the window functions `require` that `date` is at least `SEARCH_HORIZON_DAYS + 1`
  days from `LocalDate.MIN`/`MAX` (message names no date).
- [ ] **Step 4: Run to pass** and `./gradlew detekt`. Expected: PASS, no findings.
- [ ] **Step 5: Commit** `feat(lifecycle): business day rule (#507)`.

---

### Task 4: The stores and the calendar profile source

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarPorts.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/JooqMarketHolidayStore.kt`,
  `JooqBusinessCalendarClosureStore.kt`, `JooqCalendarProfileSource.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/JooqBusinessCalendarStoresIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 1's tables, Task 3's enums and `BusinessCalendarDefaults`.
- Produces:

```kotlin
data class MarketHoliday(
    val id: UUID, val marketCode: String, val holidayDate: LocalDate, val name: String,
    val sourceCitation: String, val status: MarketHolidayStatus,
    val createdAt: Instant, val updatedAt: Instant,
)
data class NewMarketHoliday(
    val marketCode: String, val holidayDate: LocalDate, val name: String,
    val sourceCitation: String, val actorId: UUID,
)
/** Optional filters, AND-combined; [from] and [to] inclusive. */
data class MarketHolidayFilter(
    val marketCode: String? = null, val from: LocalDate? = null, val to: LocalDate? = null,
    val status: MarketHolidayStatus? = null, val page: Int = 0, val size: Int = 25,
)
interface MarketHolidayStore {
    /** DuplicateKeyException on uq_market_public_holiday_date. */
    fun insert(holiday: NewMarketHoliday): MarketHoliday
    fun findById(id: UUID): MarketHoliday?
    /** FOR UPDATE; requires an active transaction. */
    fun lockById(id: UUID): MarketHoliday?
    /** Guarded on status = ACTIVE; null when the guard fails. */
    fun rename(id: UUID, name: String, actorId: UUID): MarketHoliday?
    fun cancel(id: UUID, actorId: UUID): MarketHoliday?
    /** Ordered by holiday_date, id. */
    fun search(filter: MarketHolidayFilter): List<MarketHoliday>
    fun count(filter: MarketHolidayFilter): Long
    /** ACTIVE holidays of [marketCode] in [window]. */
    fun activeDates(marketCode: String, window: ClosedRange<LocalDate>): Set<LocalDate>
}

data class BusinessCalendarClosure(
    val id: UUID, val organisationId: UUID, val branchId: UUID?, val closureDate: LocalDate,
    val reason: String, val status: ClosureStatus, val proposedBy: UUID, val proposedAt: Instant,
    val decidedBy: UUID?, val decidedAt: Instant?, val decisionReason: String?,
    val cancelledBy: UUID?, val cancelledAt: Instant?, val cancellationReason: String?,
)
data class NewClosure(
    val organisationId: UUID, val branchId: UUID?, val closureDate: LocalDate,
    val reason: String, val proposedBy: UUID,
)
/** [visibleBranchIds] null: every closure; otherwise those branches' plus every tenant-wide one. */
data class ClosureFilter(
    val organisationId: UUID, val visibleBranchIds: Set<UUID>? = null,
    val branchId: UUID? = null, val status: ClosureStatus? = null,
    val from: LocalDate? = null, val to: LocalDate? = null, val page: Int = 0, val size: Int = 25,
)
interface BusinessCalendarClosureStore {
    /** DuplicateKeyException on uq_business_calendar_closure_pending. */
    fun insert(closure: NewClosure): BusinessCalendarClosure
    fun approvedExists(organisationId: UUID, branchId: UUID?, closureDate: LocalDate): Boolean
    fun findById(organisationId: UUID, id: UUID): BusinessCalendarClosure?
    /** FOR UPDATE; requires an active transaction. */
    fun lockById(organisationId: UUID, id: UUID): BusinessCalendarClosure?
    /**
     * PENDING -> [status] (APPROVED, REJECTED or WITHDRAWN), guarded on PENDING; [reason] only for
     * REJECTED. Null when the guard fails; DuplicateKeyException on uq_..._approved.
     */
    fun decide(row: BusinessCalendarClosure, status: ClosureStatus, actorId: UUID,
               reason: String?): BusinessCalendarClosure?
    /** APPROVED -> CANCELLED, guarded on APPROVED; null when the guard fails. */
    fun cancel(row: BusinessCalendarClosure, actorId: UUID, reason: String):
        BusinessCalendarClosure?
    /** Ordered by closure_date, id. */
    fun search(filter: ClosureFilter): List<BusinessCalendarClosure>
    fun count(filter: ClosureFilter): Long
    /** APPROVED dates in [window]: tenant-wide ones, plus [branchId]'s when it is not null. */
    fun approvedDates(organisationId: UUID, branchId: UUID?, window: ClosedRange<LocalDate>):
        Set<LocalDate>
}

/** The market and weekend a tenant's calendar uses (decision D). */
data class CalendarProfile(val marketCode: String, val weekendDays: Set<DayOfWeek>)
interface CalendarProfileSource {
    /** ResourceNotFoundException for an unknown organisation, or a branch not in it. */
    fun profileOf(organisationId: UUID, branchId: UUID?): CalendarProfile
    /** The greatest current business date of any organisation whose country is [marketCode]. */
    fun greatestBusinessDateIn(marketCode: String): LocalDate?
}
```

  Writes set `created_at`/`updated_at`/`proposed_at`/`decided_at`/`cancelled_at` to
  `DSL.currentOffsetDateTime()`, `created_by`/`updated_by` to the actor, and `row_version + 1` on
  every update. Queries name tables through jOOQ (no hand-written SQL); `approvedDates` reads
  `branch_key IN (all-zero, branchId)` so it uses `uq_business_calendar_closure_approved`.

- [ ] **Step 1: Write the failing tests** (`@SpringBootTest`, the application `DSLContext`, each
  write in `TransactionTemplate`):

```kotlin
@Test fun `a holiday is inserted, renamed and cancelled, and a cancelled date can be reused`()
@Test fun `a rename or cancel of a cancelled holiday returns null`()
@Test fun `activeDates reads only the market's active holidays inside the window`()
// MW 25-12-2027, MW 26-12-2027 CANCELLED, ZM 27-12-2027, MW 01-01-2029 outside the window
// -> activeDates("MW", 2027-12-01..2028-12-31) == {25-12-2027}
@Test fun `approvedDates reads tenant-wide closures, plus the branch's only when asked`()
// tenant-wide APPROVED 24-12, branch-A APPROVED 29-12, branch-A PENDING 30-12:
// (org, null) -> {24-12}; (org, A) -> {24-12, 29-12}; (org, B) -> {24-12}
@Test fun `decide is guarded on PENDING and cancel on APPROVED`()
@Test fun `a second approved closure for the scope and date fails on the unique index`()
// DuplicateKeyException from decide
@Test fun `the closure search restricts to visible branches plus tenant-wide closures`()
@Test fun `lockById outside a transaction is refused`()
// IllegalStateException
@Test fun `the profile is the organisation's country and the stand-in weekend`()
// KE tenant -> CalendarProfile("KE", {SATURDAY, SUNDAY});
// another tenant's branch -> ResourceNotFoundException; unknown organisation -> same
@Test fun `greatestBusinessDateIn reads the latest business date of the market's tenants`()
// two fresh tenants set (owner) to country RW with business dates 2030-01-01 and 2030-02-01
// -> 2030-02-01; "BI" (no tenant) -> null
```

- [ ] **Step 2: Run to fail.**
  `./gradlew test --tests '*JooqBusinessCalendarStoresIntegrationTests'`.
- [ ] **Step 3: Implement** the ports file and the three adapters (`@Component`, constructor
  `DSLContext`). `lockById` asserts `TransactionSynchronizationManager.isActualTransactionActive()`
  first, as `JooqBusinessDateStore.lockCurrentForPosting` does.
- [ ] **Step 4: Run to pass**, then `./gradlew detekt`.
- [ ] **Step 5: Commit** `feat(lifecycle): business calendar stores (#507)`.

---

### Task 5: The `BusinessCalendar` port

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/BusinessCalendar.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarService.kt`,
  `BusinessCalendarErrors.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 3 (`BusinessDayRule`), Task 4 (`CalendarProfileSource`, `MarketHolidayStore
  .activeDates`, `BusinessCalendarClosureStore.approvedDates`).
- Produces:

```kotlin
package com.finaxis.platform.lifecycle

/**
 * A tenant's business days (#507, ADR 0060): not a weekend day, not an ACTIVE holiday of the
 * tenant's market, not an APPROVED closure of the tenant, nor of [branchId] when one is given.
 * Dates are calendar dates; nothing here reads a clock or converts a zone. The business date is
 * not moved by it.
 */
interface BusinessCalendar {
    fun isBusinessDay(organisationId: UUID, branchId: UUID?, date: LocalDate): Boolean
    /** First business day strictly after [date]; 409 no_business_day past 370 days. */
    fun nextBusinessDay(organisationId: UUID, branchId: UUID?, date: LocalDate): LocalDate
    /** Last business day strictly before [date]; same refusal. */
    fun previousBusinessDay(organisationId: UUID, branchId: UUID?, date: LocalDate): LocalDate
}

object BusinessCalendarErrors { /* the sixteen codes of Global Constraints, as const vals */ }
```

  `BusinessCalendarService : BusinessCalendar` is a `@Service`, each method
  `@Transactional(readOnly = true)`: one `profileOf`, then the window's holidays and closures
  (two queries), then `BusinessDayRule`. `isBusinessDay` uses the one-day window `date..date`.
  It takes no caller and makes no permission check: it is called by application code, never by a
  web adapter (KDoc says so; no controller may inject it).

- [ ] **Step 1: Write the failing tests** (a `KE` tenant `ke` with head office `A` and a second
  branch `B` inserted as the owner; a second tenant `tz` whose `country_code` the owner sets to
  `TZ`; holidays and closures written through the Task 4 stores inside a transaction, using
  `kenyaYearEnd` minus 24-12-2027, which is instead an APPROVED tenant-wide closure of `ke`):

```kotlin
@Test fun `holidays apply by the tenant's market and only while active`() {
    // own dates (holidays are global): KE 15-12-2031 ACTIVE; TZ 16-12-2031 ACTIVE;
    // KE 17-12-2031 CANCELLED
    assertFalse(calendar.isBusinessDay(ke, null, d("2031-12-15")))
    assertTrue(calendar.isBusinessDay(tz, null, d("2031-12-15")))
    assertFalse(calendar.isBusinessDay(tz, null, d("2031-12-16")))
    assertTrue(calendar.isBusinessDay(ke, null, d("2031-12-16")))
    assertTrue(calendar.isBusinessDay(ke, null, d("2031-12-17")))
}
@Test fun `a branch closure closes only its branch and a tenant closure closes every branch`() {
    // ke: tenant-wide APPROVED 24-12-2027; branch A APPROVED 29-12-2027; branch B PENDING 30-12
    assertFalse(calendar.isBusinessDay(ke, a, d("2027-12-24")))
    assertFalse(calendar.isBusinessDay(ke, b, d("2027-12-24")))
    assertFalse(calendar.isBusinessDay(ke, a, d("2027-12-29")))
    assertTrue(calendar.isBusinessDay(ke, b, d("2027-12-29")))
    assertTrue(calendar.isBusinessDay(ke, null, d("2027-12-29")))
    assertTrue(calendar.isBusinessDay(ke, b, d("2027-12-30")))
}
@Test fun `next and previous cross the year end over consecutive closed days`() {
    assertEquals(d("2027-12-29"), calendar.nextBusinessDay(ke, null, d("2027-12-23")))
    assertEquals(d("2027-12-30"), calendar.nextBusinessDay(ke, a, d("2027-12-23")))
    assertEquals(d("2028-01-04"), calendar.nextBusinessDay(ke, null, d("2027-12-30")))
    assertEquals(d("2027-12-30"), calendar.previousBusinessDay(ke, null, d("2028-01-04")))
    assertEquals(d("2027-12-23"), calendar.previousBusinessDay(ke, a, d("2027-12-30")))
}
@Test fun `a branch of another tenant is not found`()
@Test fun `a year of closures is a conflict naming no date`()
// 371 tenant-wide APPROVED closures from 02-01-2030 (inserted as the owner in one statement):
// ConflictException with code lifecycle.business_calendar_no_business_day
```

- [ ] **Step 2: Run to fail.** `./gradlew test --tests '*BusinessCalendarIntegrationTests'`.
- [ ] **Step 3: Implement.** Map a null `BusinessDayRule` result to
  `ConflictException(NO_BUSINESS_DAY, "No business day within 370 days of the given date.")`.
- [ ] **Step 4: Run to pass**, then `./gradlew detekt` and `./gradlew test --tests
  '*ModulithArchitectureTest'`.
- [ ] **Step 5: Commit** `feat(lifecycle): business calendar port (#507)`.

---

### Task 6: Market holidays (platform, single-step)

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/MarketHolidayService.kt`,
  `BusinessCalendarAudit.kt`, `BusinessCalendarChangeRecorder.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/application/calendar/MarketHolidayServiceIntegrationTests.kt`

**Interfaces:**
- Consumes: `PermissionGuard.requirePlatformPermission`, `AuditService`,
  `ConfigurationChangeRecorder`, `Clock`, Task 4's `MarketHolidayStore` and
  `CalendarProfileSource.greatestBusinessDateIn`, `PlatformOrganisation.ID`.
- Produces:

```kotlin
data class CreateMarketHolidayCommand(
    val caller: PlatformCaller, val marketCode: String, val holidayDate: LocalDate,
    val name: String, val sourceCitation: String,
)
data class MarketHolidayPage(val items: List<MarketHoliday>, val totalItems: Long)

@Service
class MarketHolidayService {
    @Transactional fun create(command: CreateMarketHolidayCommand): MarketHoliday
    @Transactional fun rename(holidayId: UUID, name: String, caller: PlatformCaller): MarketHoliday
    @Transactional fun cancel(holidayId: UUID, caller: PlatformCaller): MarketHoliday
    /** Gated by business_calendar.view in the platform organisation. */
    @GatedRead @Transactional(readOnly = true)
    fun list(filter: MarketHolidayFilter, caller: PlatformCaller): MarketHolidayPage
    @GatedRead @Transactional(readOnly = true)
    fun get(holidayId: UUID, caller: PlatformCaller): MarketHoliday
    /** ACTIVE holidays of the caller's tenant's market; business_calendar.view in the tenant. */
    @GatedRead @Transactional(readOnly = true)
    fun listForTenant(from: LocalDate?, to: LocalDate?, page: Int, size: Int,
                      caller: TenantCaller): MarketHolidayPage
}

/** Audit rows of the calendar (decision L): MEDIUM, ids and states only. */
@Component class BusinessCalendarAudit(auditService: AuditService) {
    fun holiday(action: String, actorId: UUID, holiday: MarketHoliday)
    // later (Task 7): closure(...), denied(...)
}

/** Configuration change rows of the calendar (decision L, W4). */
@Component class BusinessCalendarChangeRecorder(recorder: ConfigurationChangeRecorder) {
    fun holidayCreated(actorId: UUID, holiday: MarketHoliday)        // ADD x5
    fun holidayChanged(actorId: UUID, before: MarketHoliday, after: MarketHoliday) // MODIFY diff
    // later (Task 7): closureProposed, closureChanged
}
```

  Order inside `create`: permission (`MARKET_HOLIDAY_MANAGE`, which also checks
  `business_calendar.view` through the adapter); market code (decision J); text bounds (`name`
  1-200, `source_citation` 1-500, a non-whitespace character, code points:
  `lifecycle.market_holiday_text_invalid`); date rule (decision I, `Clock` in UTC); insert
  (`DuplicateKeyException` → `MARKET_HOLIDAY_EXISTS`); audit; change rows. `rename` and `cancel`:
  permission, `lockById` (404), `ACTIVE` or `MARKET_HOLIDAY_NOT_ACTIVE`, the date rule for cancel
  only, the guarded write, audit, change rows. `listForTenant`: `branchVisibility(caller,
  org, VIEW).requireListRestriction()` (any grant in the tenant), then the market from
  `CalendarProfileSource.profileOf(org, null)`, status `ACTIVE`. A `to` before `from` is the web
  layer's 400; the service also `require`s it.

- [ ] **Step 1: Write the failing tests** (platform operator from
  `fixture.createPlatformOperator()`, calls in `withRequestContext`; a fixed `Clock` is not
  needed: use dates in 2099, except where the rule is under test):

```kotlin
@Test
fun `a platform operator creates, renames and cancels a holiday, recorded with values`() {
    // create KE 25-12-2099 "Christmas Day", "Public Holidays Act (Cap. 110), s. 2"
    // configuration_change under PLATFORM org, entity MARKET_PUBLIC_HOLIDAY: five ADD rows in the
    // order market_code, holiday_date ("25-12-2099"), name, source_citation, status ("ACTIVE");
    // rename -> one MODIFY row on name; cancel -> one MODIFY row on status ACTIVE -> CANCELLED
    // audit_event rows market_holiday.create/rename/cancel, tenant PLATFORM, severity MEDIUM,
    // metadata exactly {marketCode=KE, status=...}: the name and citation appear in no audit column
}
@Test fun `a holiday on or before the market's current date is refused`() {
    // UTC today + 1 -> market_holiday_date_not_future, UTC today + 2 accepted (market UG);
    // a fresh tenant whose country_code (owner) is UG and business date 2099-06-01:
    // UG 2099-05-31 and 2099-06-01 refused, UG 2099-06-02 accepted
}
@Test fun `a second active holiday for the market and date is a conflict`()
@Test fun `an invalid market, a blank name and an oversized citation are refused`()
// "ZZ", "ke", "XX" (not ISO) -> market_holiday_market_invalid; " " name, 501-code-point citation
// -> market_holiday_text_invalid; nothing written (no audit or change row)
@Test fun `renaming or cancelling a cancelled holiday is a conflict`()
@Test fun `a caller without market_holiday.manage is refused by name before any lookup`()
// grantPlatformPermissionsExactly(actor, "business_calendar.view"): create and cancel of an
// unknown id -> MissingPermissionException "Missing permission: market_holiday.manage."
// grantPlatformPermissionsExactly(actor, "market_holiday.manage"):
// -> "Missing permission: business_calendar.view."
@Test fun `a tenant reads only its market's active holidays, paginated by date`()
```

- [ ] **Step 2: Run to fail.** `./gradlew test --tests '*MarketHolidayServiceIntegrationTests'`.
- [ ] **Step 3: Implement** the three classes.
- [ ] **Step 4: Run to pass**, then `./gradlew detekt` and
  `./gradlew test --tests '*PermissionFreeReadRuleTests'
  --tests '*ConfigurationChangeStoreAccessRuleTests'`.
- [ ] **Step 5: Commit** `feat(lifecycle): market holidays (#507)`.

---

### Task 7: Tenant and branch closures (maker-checker)

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarClosureService.kt`
- Modify: `BusinessCalendarAudit.kt`, `BusinessCalendarChangeRecorder.kt` (closure methods)
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/application/calendar/BusinessCalendarClosureServiceIntegrationTests.kt`

**Interfaces:**
- Consumes: `PermissionGuard` (`requireTenantPermission`, `requireBranchPermission`,
  `mutationBranchVisibility`, `branchVisibility`), `BusinessDateStore.current` /
  `lockCurrentForPosting`, `AuditService.requireNotPlatformOrganisation`, Task 4's closure store,
  Task 6's audit and recorder classes.
- Produces:

```kotlin
data class ProposeClosureCommand(
    val caller: TenantCaller, val branchId: UUID?, val closureDate: LocalDate, val reason: String,
)
data class ClosureDecisionCommand(
    val caller: TenantCaller, val closureId: UUID, val reason: String? = null,
)
data class ClosurePage(val items: List<BusinessCalendarClosure>, val totalItems: Long)

@Service
class BusinessCalendarClosureService {
    @Transactional fun propose(command: ProposeClosureCommand): BusinessCalendarClosure
    @Transactional fun approve(command: ClosureDecisionCommand): BusinessCalendarClosure
    @Transactional fun reject(command: ClosureDecisionCommand): BusinessCalendarClosure
    @Transactional fun withdraw(command: ClosureDecisionCommand): BusinessCalendarClosure
    @Transactional fun cancel(command: ClosureDecisionCommand): BusinessCalendarClosure
    @GatedRead @Transactional(readOnly = true)
    fun list(filter: ClosureFilter, caller: TenantCaller): ClosurePage   // visibility applied here
    @GatedRead @Transactional(readOnly = true)
    fun get(closureId: UUID, caller: TenantCaller): BusinessCalendarClosure
}
```

  The organisation is always `caller.activeOrganisationId`; the `PLATFORM` organisation is refused
  first (`requireNotPlatformOrganisation`). Order in `propose`: permission (decision K); the reason
  (`requireReason`-style: blank → `REASON_REQUIRED`, over 500 code points → `REASON_TOO_LONG`);
  the business date (`current`, missing → `BUSINESS_DATE_MISSING`; `closureDate` not after it →
  `CLOSURE_DATE_NOT_FUTURE`); `approvedExists` → `CLOSURE_ALREADY_APPROVED`; insert
  (`DuplicateKeyException` → `CLOSURE_PENDING_EXISTS`); audit `CLOSURE_PROPOSE`; change rows
  (`ADD`).
  Decisions: `mutationBranchVisibility(code)`; `lockById` (null: 404 for `AllBranches`, else the
  same 403 as an invisible row: `ForbiddenOperationException()`); visibility of the row's scope
  (decision K); the status (`NOT_PENDING` / `NOT_APPROVED`); the second-person rule (decision M:
  approve, reject, cancel refuse `proposedBy == actor` with `CLOSURE_SELF_DECISION`; withdraw
  refuses `proposedBy != actor` with `CLOSURE_NOT_PROPOSER`, each audited `DENIED` with
  `recordIndependently`, severity `HIGH`, reason the code); reasons for reject and cancel; approve
  and cancel then `lockCurrentForPosting` and the future-date rule; the guarded write (null →
  `NOT_PENDING`/`NOT_APPROVED`; `DuplicateKeyException` on approve → `CLOSURE_ALREADY_APPROVED`);
  audit; change rows (`MODIFY` on `status`; `approvedBy = actor` on approve only). Audit metadata:
  `status`, `scope` (`TENANT`/`BRANCH`), `reasonLength` on reject and cancel; `branchId` is the
  audit row's branch.

- [ ] **Step 1: Write the failing tests** (tenant `ke`, business date set to `01-12-2099` as the
  owner; `maker` and `checker` granted `business_calendar.propose` and `.approve` tenant-wide with
  views; `branchMaker` granted propose on branch `A` only; calls in `withRequestContext`):

```kotlin
@Test fun `a maker proposes, a checker approves, and the calendar closes the day`() {
    // propose tenant-wide 24-12-2099; approve by checker; BusinessCalendar.isBusinessDay false
    // change rows: ADD closure_date "24-12-2099", ADD status "PENDING", then MODIFY status
    // PENDING -> APPROVED with approved_by = checker; no row for reason
    // audit rows closure_propose and closure_approve: metadata {status, scope=TENANT}, no date
}
@Test fun `the proposer cannot approve, reject or cancel their own closure`() {
    // each -> ForbiddenOperationException lifecycle.business_calendar_closure_self_decision,
    // one DENIED audit row each (committed: read after the failed call), closure unchanged
}
@Test fun `only the proposer withdraws`()
@Test fun `a rejection and a cancellation need a reason, kept on the row and out of the logs`()
@Test fun `an approval after the business date reached the closure is refused`() {
    // propose 03-12-2099; owner moves the business date to 03-12-2099; approve ->
    // business_calendar_closure_date_not_future; likewise cancel of an approved 05-12-2099 once
    // the date is 05-12-2099
}
@Test fun `a second pending closure for the scope and date is a conflict, another scope is not`()
@Test fun `a closure already approved for the scope and date refuses a new proposal`()
@Test fun `a branch-scoped proposer proposes for its branch but not tenant-wide`() {
    // branchMaker: branch A ok; branch B and branch null -> MissingPermissionException naming
    // business_calendar.propose
}
@Test fun `a decision on an unknown or invisible closure is the same 403 for a branch holder`()
// and a 404 for a tenant-wide holder's unknown id
@Test fun `a branch viewer lists its branch's closures and every tenant-wide closure`()
@Test fun `a caller without the view is refused by name`()
// grantTenantPermissionsExactly(actor, "business_calendar.propose") -> propose names
// business_calendar.view
```

- [ ] **Step 2: Run to fail.**
  `./gradlew test --tests '*BusinessCalendarClosureServiceIntegrationTests'`.
- [ ] **Step 3: Implement.** Split the service with a private helper class (`ClosureDecisions`)
  rather than suppress Detekt's `TooManyFunctions` or `LongMethod`.
- [ ] **Step 4: Run to pass**, then `./gradlew detekt`.
- [ ] **Step 5: Commit** `feat(lifecycle): business calendar closures with maker-checker (#507)`.

---

### Task 8: Platform market-holiday routes

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformMarketHolidayController.kt`,
  `CalendarQueryDates.kt`, `dto/BusinessCalendarApiDtos.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformMarketHolidayApiIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 6's `MarketHolidayService`; `CallerContextResolver.getPlatformCaller()`.
- Produces (DTOs, `snake_case` by the global naming strategy):

```kotlin
data class CreateMarketHolidayRequest(
    @field:NotBlank @field:Pattern(regexp = "^[A-Z]{2}$") val marketCode: String?,
    @field:NotNull @field:JsonFormat(pattern = "dd-MM-yyyy") val holidayDate: LocalDate?,
    @field:NotBlank @field:Size(max = 200) val name: String?,
    @field:NotBlank @field:Size(max = 500) val sourceCitation: String?,
)
data class RenameMarketHolidayRequest(@field:NotBlank @field:Size(max = 200) val name: String?)
data class MarketHolidayResponse(
    val id: UUID, val marketCode: String,
    @field:JsonFormat(pattern = "dd-MM-yyyy") val holidayDate: LocalDate,
    val name: String, val sourceCitation: String, val status: String,
    val createdAt: OffsetDateTime, val updatedAt: OffsetDateTime,
)
/** Strict dd-MM-yyyy; anything else InvalidRequestException("invalid_parameter", ...). */
internal fun parseCalendarQueryDate(raw: String?, name: String): LocalDate?
```

  `ApiPaths.Routes.PLATFORM_MARKET_HOLIDAYS = "$PLATFORM/market-holidays"` and
  `ApiPaths.PLATFORM_MARKET_HOLIDAYS`. Controller: `@RequestMapping(ApiPaths.Routes
  .PLATFORM_MARKET_HOLIDAYS, version = ApiPaths.VERSION)`, tag "Platform Market Holidays"; mutations
  `@PreAuthorize("hasAuthority('market_holiday.manage')")` and
  `@IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)`; GETs
  `@PreAuthorize("hasAuthority('business_calendar.view')")`, `requireValidPage`. `POST` answers
  `201`. Error `@ApiResponse`s only where they say why (409 duplicate or not active, 422 market,
  text or date), no `content`, per `ControllerErrorResponseRuleTests`.

- [ ] **Step 1: Write the failing tests** (MockMvc with a platform `AppPrincipalAuthenticationToken`
  whose `permissions` include the route's code, as `ConfigurationChangeApiIntegrationTests` builds
  one; the database grants decide the service check):

```kotlin
@Test fun `create, read, rename and cancel a holiday over HTTP`()
// POST {"market_code":"KE","holiday_date":"25-12-2098","name":"Christmas Day",
//       "source_citation":"Public Holidays Act (Cap. 110)"} -> 201, body holiday_date "25-12-2098";
// GET /{id} -> 200; PATCH {"name":"Christmas"} -> 200; POST /{id}/cancel -> 200 status CANCELLED;
// a replay of the POST with the same Idempotency-Key answers the same 201 body
@Test fun `the list filters by market, window and status and pages by date`()
@Test fun `an ISO date, a reversed window and a bad body are 400s`()
// from=2098-12-25 -> 400 invalid_parameter; to before from -> 400; missing source_citation ->
// 400 validation_failed
@Test fun `a caller without market_holiday.manage in the database gets a named 403`()
// token carries the authority, the database grants only business_calendar.view ->
// 403, detail "Missing permission: market_holiday.manage."
@Test fun `a duplicate holiday is a 409 and a past date a 422`()
```

- [ ] **Step 2: Run to fail.** `./gradlew test --tests '*PlatformMarketHolidayApiIntegrationTests'`.
- [ ] **Step 3: Implement** the route constants, DTOs, the date parser and the controller.
- [ ] **Step 4: Run to pass**, then `./gradlew test --tests '*ApiVersioningArchitectureTest'
  --tests '*ControllerErrorResponseRuleTests' --tests '*RequestBodyValidationArchitectureTest'
  --tests '*PermissionFreeReadRuleTests'` and `./gradlew detekt`.
- [ ] **Step 5: Commit** `feat(lifecycle): platform market holiday routes (#507)`.

---

### Task 9: Tenant business-calendar routes

**Files:**
- Modify: `ApiPaths.kt`, `dto/BusinessCalendarApiDtos.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/BusinessCalendarController.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/BusinessCalendarApiIntegrationTests.kt`

**Interfaces:**
- Consumes: Tasks 6-7 services, `CallerContextResolver.getTenantCaller()`, Task 8's parser and
  `MarketHolidayResponse`.
- Produces:

```kotlin
data class ProposeClosureRequest(
    val branchId: UUID?,
    @field:NotNull @field:JsonFormat(pattern = "dd-MM-yyyy") val closureDate: LocalDate?,
    @field:NotBlank @field:Size(max = 500) val reason: String?,
)
data class ClosureReasonRequest(@field:NotBlank @field:Size(max = 500) val reason: String?)
data class ClosureResponse(
    val id: UUID, val branchId: UUID?,
    @field:JsonFormat(pattern = "dd-MM-yyyy") val closureDate: LocalDate,
    val reason: String, val status: String, val proposedBy: UUID, val proposedAt: OffsetDateTime,
    val decidedBy: UUID?, val decidedAt: OffsetDateTime?, val decisionReason: String?,
    val cancelledBy: UUID?, val cancelledAt: OffsetDateTime?, val cancellationReason: String?,
)
```

  `ApiPaths.Routes.BUSINESS_CALENDAR = "$TENANT/business-calendar"` and the absolute twin. Paths
  `/holidays`, `/closures`, `/closures/{closure_id}`, `/closures/{closure_id}/{approve|reject|
  withdraw|cancel}`. GETs carry **no** `@PreAuthorize` (decision K: target-aware, the service is
  the only check); mutations carry `@PreAuthorize` with their code (`withdraw`: propose; `reject`
  and `cancel`: approve) and `@IdempotentMutation(scope = IdempotencyScopeKind.TENANT)`. `POST
  /closures` answers `201`. The GETs are `@GatedRead` service calls only.

- [ ] **Step 1: Write the failing tests** (tenant from the fixture, business date `01-12-2099`
  set as the owner, `maker`, `checker` and a branch viewer):

```kotlin
@Test fun `a closure is proposed, approved and cancelled over HTTP`()
// POST {"closure_date":"24-12-2099","reason":"Staff day"} -> 201 status PENDING;
// checker approve -> 200 APPROVED; another approver cancel {"reason":"Re-opened"} -> CANCELLED
@Test fun `a maker approving their own closure is a 403 and audited DENIED`()
// 403 code lifecycle.business_calendar_closure_self_decision; audit_event row DENIED
@Test fun `the tenant reads its market's active holidays`()
// KE 10-03-2097 and TZ 11-03-2097 seeded through the store;
// GET /holidays?from=01-03-2097&to=31-03-2097 -> only the KE one
@Test fun `a branch viewer lists only its branch's and the tenant's closures`()
@Test fun `a caller without business_calendar.propose in the database gets a named 403`()
@Test fun `a past closure date is a 422 and a duplicate pending closure a 409`()
@Test fun `another tenant's closure id is a 404 for a tenant-wide holder`()
```

- [ ] **Step 2: Run to fail.** `./gradlew test --tests '*BusinessCalendarApiIntegrationTests'`.
- [ ] **Step 3: Implement** the controller and DTOs.
- [ ] **Step 4: Run to pass**, then the four architecture tests of Task 8 Step 4 and `./gradlew
  detekt spotlessCheck`.
- [ ] **Step 5: Commit** `feat(lifecycle): tenant business calendar routes (#507)`.

---

### Task 10: Documentation and verification

**Files:**
- Modify: `CLAUDE.md`, `docs/database/regulatory-erd.md`,
  `docs/adr/0060-regulatory-packs-and-market-policy.md`, `docs/api/foundation-api.md`,
  `docs/security/authorization-model.md`, `docs/architecture/audit-logging.md`,
  `src/main/java/com/finaxis/platform/lifecycle/package-info.java` (Javadoc only: "business
  calendar" joins the list; the `BIAN: none —` line stays)

- [ ] **Step 1: Write the documentation.**
  - `CLAUDE.md` "Implementation status": `lifecycle` also holds the business calendar (#507:
    market holidays, tenant and branch closures, the `BusinessCalendar` port). "Database and
    identifiers": a `V62__business_calendar.sql` bullet in the house style (two tables, four
    permissions `…007`-`…010` with their grants, narrowed grants, no trigger, not idempotent;
    **the port's market is `organisation.country_code` and its weekend the Saturday-Sunday stand-in
    until #510/#512 replace `JooqCalendarProfileSource`**; the business date is not moved by
    it); the
    `V<N>` summary line "`V62` is the business calendar (two tables, four permissions)"; the
    catalogue is now 107 codes, 106 `ACTIVE`. Under "Authorization", one bullet: a closure's
    proposer never approves, rejects or cancels it, only the proposer withdraws, and decisions use
    the authorised combined lookup.
  - ERD: the first paragraph adds "#507's two tables are built (`V62`)"; under "Column definitions
    for the #507 tables" an "As built (#507)" block with decisions A-N in one line each; mark the
    `…007`-`…010` rows allocated; cross-links row #507 built.
  - ADR 0060 "Status": "#507 built `V62`, the business calendar (D13's `lifecycle` part, Q7, Q8):
    market holidays, tenant and branch closures and the `BusinessCalendar` port".
  - `docs/api/foundation-api.md`: a "Business calendar (#507)" section with the route table of
    Global Constraints, the error codes and the date rules (decisions H, I).
  - `docs/security/authorization-model.md`: the four codes (ids, kinds, scopes, risks, views,
    holders), the market-holiday view pairing (decision C), the closure second-person rules.
  - `docs/architecture/audit-logging.md`: the eight audit actions and the change-row columns.
- [ ] **Step 2: Focused verification** (the controller runs `qualityGate`):

Run: `./gradlew spotlessCheck detekt --rerun-tasks --no-build-cache --warning-mode all`
Expected: BUILD SUCCESSFUL, no Kotlin, Java or Gradle warning.

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.*' --tests
'com.finaxis.platform.architecture.*' --tests 'com.finaxis.platform.foundation.*' --tests
'*PermissionCatalogueMetadataTests' --tests '*JooqIamPermissionQueriesTests' --tests
'*RegulatoryPackPermissionsIntegrationTests' --tests '*SeededRolesDriftTests' --tests
'*HighRiskOperationAuditCoverageTests' --tests '*BianModuleMappingTests' --tests
'*IdentifierGenerationRuleTests' --tests '*ModulithArchitectureTest'`
Expected: PASS.

- [ ] **Step 3: Commit** `docs: record the business calendar (#507)`.

The controller then runs `./gradlew qualityGate`, squashes the branch to one commit (Global
Constraints) and records decisions A-N in the pull request description as advisor decisions taken
on the owner's behalf, with the open questions below.

## Open questions (for the PR; none blocks this issue)

1. **The weekend when the pack has none.** `weekend_days` is `GAP` in every pack (ERD), so when
   #510's snapshot replaces the stand-in it has nothing to read. Recommendation: the owner signs off
   `["SATURDAY","SUNDAY"]` for all four packs so #511 seeds it (cited `owner decision <date>`), and
   the port keeps the stand-in only until then; alternatively the port falls back to the stand-in
   for good when the key is absent.
2. **Back-dated holidays (decision I).** A holiday gazetted at short notice for a day a tenant has
   already reached cannot be entered. Recommendation: keep the refusal (a due date computed on that
   day must not change after the fact); if the owner wants it, add a break-glass permission in a
   later migration.
3. **Non-admin bundles (decision C).** No seeded `BRANCH_MANAGER` or operator role gets
   `business_calendar.view` or `.propose`, by the ERD's E0 rule. Recommendation: keep; a tenant
   composes its own role.
4. **Reasons on holiday cancellation and closure withdrawal.** The ERD gives neither a column, so
   neither takes a reason; the audit and change rows say who and when. Recommendation: accept; a
   reason column is a later forward migration if a regulator asks.
