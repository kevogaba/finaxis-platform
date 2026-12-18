# E0.11 (#508): Authority Limits Per Role And User Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Let a tenant cap the amount a role or a user may approve or reverse (SASRA App. 6 debit
and credit limits): one `authority_limit` table, approved by a second person and recorded in the
configuration change log; an `AuthorityLimits.check` port answering `WITHIN`, `OVER` or
`NONE_CONFIGURED`; and the first two adopters, manual-journal approval (`JOURNAL_APPROVE`) and
journal reversal (`JOURNAL_REVERSE`), which refuse an act over the actor's limit with a named code
and a `DENIED` audit row that names the class and never the amount. A tenant with no limit sees no
change (ADR 0060 D10).

**Architecture:** One migration, `V63__authority_limits.sql`, transcribes the ERD's `#508` table
with its narrowed grant and seeds `authority_limit.view`, `.propose` and `.approve`
(`42000000-…-011` to `…013`). The port and its vocabulary live in a new `common` named interface,
`common::authority` (decision B), so accounting (and later E4/E6 modules) can call it without
depending on `iam`, which already depends on `accounting`. The `iam` module (D13) owns everything
else: the pure resolution rule in `iam.domain`, the jOOQ store, the resolver that implements the
port, the maker-checker service (`V53`/`V56`'s request-and-approval shape, no FSM log) and the
routes. Accounting wraps the port in one `AuthorityLimitGuard` that refuses through
`AccountingControls`, and calls it from `ManualJournalService.approveInTransaction` and
`JournalReversalService.reverse`, inside their existing `SERIALIZABLE` transactions and locks.

**Tech Stack:** Kotlin, Java 25, Spring Boot Web MVC, Spring Modulith, jOOQ (generated from the
migrations), PostgreSQL 18 via Testcontainers (`SharedTestContainers`), JUnit 5 and kotlin.test,
MockMvc.

**Spec (read all three; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D9 and W4 (the change log), **D10**
  (opt-in), **W5** (the check, its `DENIED` rows through `AccountingAuditCommands`), **Q11** (user
  limit replaces role limits; otherwise the **highest** role limit at the act's scope; functional
  currency), **Q12** (self rule through `user.assign_self`; no non-admin bundle; no view for
  `ACCOUNTING_APPROVER`), "Assumptions" (`gist_text_ops`/`gist_bpchar_ops` in `extensions`).
- `docs/database/regulatory-erd.md`: "Column definitions for the #508 table", "Writing a change
  row (#504)", "Permissions: the `42000000-…` block" (rows `…011`-`…013` and the Q12 note),
  "Database privileges, summary".
- Issue #508 (`gh api repos/kevogaba/finaxis-platform/issues/508 --jq .body`). **ADR 0060 and the
  ERD win where they differ** (list below).

### Where ADR 0060 / the ERD differ from the issue (the ADR/ERD wins)

1. **Permissions.** The issue names `authority_limit.view`, `.manage`, `.approve`. The ERD's plan
   is `authority_limit.view` (`…011`, `VIEW`, `LOW`), `authority_limit.propose` (`…012`,
   `MUTATION`, `HIGH`) and `authority_limit.approve` (`…013`, `MUTATION`, `HIGH`), module `iam`.
2. **Which role limit applies.** The issue's acceptance criterion says "the stricter of several
   roles applies". **Q11 (accepted, option A) says the highest** role limit applies; "the lowest
   applicable limit" is Q11's rejected option B. This plan builds Q11. The issue's box cannot be
   ticked as written: open question O1.
3. **Signature.** The issue's `check(actor, operationClass, amount, currency)` gains the
   organisation (a tenant table) and the act's branch (Q11's "at the act's scope"), and the
   currency must be the tenant's functional currency (Q11: "Limits are in the tenant's functional
   currency and the act's functional amount is compared").
4. **W5 step 2** ("over the limit, the act needs an approver whose own limit covers the amount")
   is met by refusal: the act rolls back, the draft stays `PENDING_APPROVAL` (or the journal stays
   unreversed), and another person whose limit covers it performs the act. No escalation queue.

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. Schema exactly as the ERD, no transition log, no FSM.** The table, columns, constraint and
  index names are the ERD's, written out in Task 1. Edges are guarded `UPDATE … WHERE status =
  'PENDING'` plus the CHECKs and the service (`V53`/`V56`/`V62`'s shape). No extra index: a
  tenant's list reads through `uq_authority_limit_organisation_id`. Alternative: a
  `TransitionDefinition` with an `authority_limit_transition_log` (a table the ERD does not have).
- **B. The port lives in `common::authority`, implemented in `iam`.** Package
  `com.finaxis.platform.common.authority` (`@NamedInterface("authority")`) holds `AuthorityLimits`,
  `AuthorityOperationClass`, `AuthorityLimitQuery` and `AuthorityLimitOutcome`. `iam` (D13's owner)
  implements it; `accounting` and `iam` add `common::authority` to `allowedDependencies`. Evidence:
  `iam` depends on `accounting` (its `package-info.java`), so `accounting` cannot depend on `iam`;
  E4/E6 modules will call the same port for their own classes, and `common::audit`
  (`ConfigurationChangeRecorder`, #504) and `common::data-keys` (#505) are the E0 precedents for a
  cross-module port in `common`. Alternative (rejected): an accounting-owned port beside
  `AccountingPermissionGuard` (the #364 precedent), which would put teller and loan classes in
  accounting's vocabulary and make every later adopter depend on accounting for a non-ledger
  control.
- **C. Outcomes.** `WITHIN` (amount `<=` the applicable limit), `OVER`, `NONE_CONFIGURED` (no
  user limit in force for the actor and no limit in force on any role the actor holds at the act's
  scope, for that class, on the business date). Only `OVER` refuses. This is the ADR's literal
  reading (W5: "within, over, or none configured"; D10). An actor without an applicable limit in a
  tenant that limited other roles therefore proceeds: open question O2 (recommended follow-up:
  fail closed when the pack's `authority_limits_required` is true).
- **D. Amounts are `BigDecimal` at the ledger's money scale, never minor units.** `max_amount` is
  `NUMERIC(23, 6)`; the wire form is the decimal string `^\d{1,17}(\.\d{1,6})?$` (the
  balance-watch threshold's pattern); comparison is `amount.compareTo(limit) <= 0` (scale-free, so
  `100` equals `100.000000`). Equal is within; a zero limit admits only a zero amount. Minor units
  are rejected: the ledger stores `NUMERIC(23, 6)` functional amounts (`total_debit_functional`),
  and a currency exponent would add a conversion and a second source of truth.
- **E. Currency is the functional currency only (Q11).** A proposal's `currency_code` must equal
  `organisation.base_currency_code` (422 `iam.authority_limit_currency_not_functional`); the
  column and the unique keys keep the currency so a later change of rule needs no migration. The
  resolver refuses a query whose currency is not the tenant's functional one with an
  `IllegalArgumentException` (a programming error: every adopter passes the functional amount).
  Alternative: compare per currency without conversion (Q11's rejected option C).
- **F. No per-branch limit; the scope is where the role is held.** The ERD's table has no branch
  column. A user limit applies everywhere. A role counts when the actor's membership is `ACTIVE`,
  the assignment `ACTIVE`, the role `ACTIVE`, and the assignment is `TENANT`-scope, or
  `BRANCH`-scope on the act's branch while that branch is `ACTIVE` (#242's rule, as
  `JooqPermissionResolutionQueries.rolePermissionCodes` applies it). An act with no branch counts
  `TENANT`-scope assignments only. Roles are not filtered by whether they grant the act's
  permission (Q11's text); open question O5.
- **G. The date is the tenant's current business date**, not the posting date: the limit governs
  the act, performed today. The resolver reads `BusinessDateStore.current` in the act's
  transaction (same snapshot as the posting's own read; no lock). No business date answers
  `NONE_CONFIGURED` (such a tenant cannot post anyway).
- **H. The check joins the act's transaction and takes no lock on limits.** `AuthorityLimits.check`
  is `@Transactional(propagation = MANDATORY)` (no `readOnly` flag: it would mean nothing on a
  joined transaction). It runs inside the adopter's
  `SERIALIZABLE` transaction, under the adopter's own lock (the manual journal's header row lock;
  the reversal's advisory lock). Limit decisions run at `READ COMMITTED` and are never
  `SERIALIZABLE`, so an act is judged on the limits committed at its snapshot, and a limit
  committing concurrently governs the next act: both orders are valid serial orders. Locking limit
  rows from the act would queue postings behind limit administration for no gain. A limit never
  starts before the business date (decision K), so nothing is retroactive.
- **I. Where the adopters check, and which amount.** *Manual-journal approval:* under the header
  lock, after `requireDifferentActorFromTheMakers` and `requireSessionOnTheJournalsBranch`, before
  `post(...)` (so no journal number is consumed and no posting telemetry fires); the amount is the
  sum of the debit lines' functional amounts as declared on the draft (`functionalAmount`, or
  `amount` for a line in the functional currency, which `V48` backfilled to `(1, amount)`); scope
  is the draft's `branchId`. A line flagged `settles_at_carrying` is restated by the engine and can
  move the posted total by the realised line (#489): accepted, the checker reviews the declared
  figures (open question O4). *Reversal:* under the advisory lock, after
  `requireReversible`/`requireDifferentActorFromTheMakers`/`requireNotDatedBeforeOriginal`, before
  the replay branch; the amount is `original.totalDebitFunctional`, the currency
  `original.functionalCurrencyCode`, the scope `original.branchId`. Product reversals through
  `PostingService.reverseInTransaction` reach the same service, so they are checked as
  `JOURNAL_REVERSE` too (open question O6).
- **J. One refusal code, the class as a fact.** `PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED =
  "accounting.authority_limit_exceeded"`, a `ForbiddenOperationException` (403, detail "The amount
  is above your authority limit for this act."). It is refused through
  `AccountingControls.refuse(attempt, failure, facts)`, a new overload, so the `DENIED` row goes
  through `AuditService.recordIndependently` and `AccountingAuditCommands.denied`, which gains an
  optional `facts` parameter; the row carries `refusalCode` and the new allow-listed key
  `operationClass` (`FactShape.ENUMERATION_NAME`), its action `journal.approve` or
  `journal.reverse`, the manual journal or original journal as resource and the act's branch.
  Never the amount, the limit or the currency. `RejectionReason.of` maps the code to `OTHER`; no
  telemetry change. Alternative: one code per class (`…_approve_…`, `…_reverse_…`): more codes for
  a fact the row already names.
- **K. Limit lifecycle (`V53`'s set, no end act).** Propose (`authority_limit.propose`) →
  `PENDING`; approve or reject (`authority_limit.approve`, never the proposer); withdraw
  (`authority_limit.propose`, the proposer only). `effective_from` must be on or after the
  tenant's business date at propose and at approve (the approval reads the business date
  `FOR SHARE` after the row locks, as #507 decision H does); `effective_to` is optional and, when
  given, not before `effective_from`. Approval supersedes the latest-starting `APPROVED` row of the
  same subject, class and currency whose window reaches the successor's start: its `effective_to`
  becomes the day before and its status `SUPERSEDED`. A successor must start strictly after that
  row's start (`iam.authority_limit_starts_before_predecessor`, refused at propose and at approve,
  before `ex_authority_limit_no_overlap` could fail). There is no act that ends a limit without a
  successor (the ERD has no status for it): open question O3.
- **L. The self rule (Q12), audited.** Proposing or approving a limit whose subject is the caller,
  or a role the caller holds `ACTIVE` at any scope, also needs `user.assign_self` tenant-wide
  (`MissingPermissionException`, a named 403), checked right after the route's own permission. At
  approve the role's holders are read under `IamAdministrationPersistence.lockRole` (the ADR 0044
  pattern: an assignment to the approver cannot land between the check and the commit). A refusal
  is recorded `DENIED` through `recordIndependently` before it is raised. Reject and withdraw take
  no self rule (they widen nothing).
- **M. Subjects.** A `ROLE` limit names a role of the caller's tenant that is not `ARCHIVED` (an
  unknown role 404 `ResourceNotFoundException()`, an archived one 409
  `iam.authority_limit_role_archived`); system roles are allowed. A `USER` limit names a user with
  a membership in the tenant that is not `REVOKED` (422 `iam.authority_limit_user_not_member`).
  The `PLATFORM` organisation is refused (403 `iam.authority_limit_platform_organisation`).
- **N. Permissions per the ERD; administrators only.** V23's rule: `PLATFORM_SUPER_ADMIN`, every
  tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` get all three; no other role does,
  `ACCOUNTING_APPROVER` included (Q12); `OrganisationBootstrapDefaults` is unchanged (`TENANT_ADMIN`
  is derived from `grant_scope`). Both mutations are `HIGH`, so each has an audit call site
  (`HighRiskOperationAuditCoverageTests`), wired in Task 2 with the audit helper so the ratchet is
  never red and `MAXIMUM_PENDING_ENFORCEMENT` is never raised.
- **O. Audit rows hold no values; change rows hold them.** One `HIGH` audit row per act
  (`authority_limit.propose`, `.approve`, `.reject`, `.withdraw`; resource `AUTHORITY_LIMIT`),
  metadata only `status`, `subjectType`, `operationClass`, `supersededLimitId` (approve, when one
  was superseded) and `reasonLength` (reject); `subjectUserId` is the typed field (V29) for a
  `USER` limit. No amount, currency or date. The change rows (#504 recorder, in the act's
  transaction, module `iam`, entity `AUTHORITY_LIMIT`, table `authority_limit`): a proposal as
  `ADD` rows of `subject_type`, `role_id` or `user_id`, `operation_class`, `currency_code`,
  `max_amount`, `effective_from`, `effective_to` (only when set), `status`; every later act as
  `MODIFY` of `status`; a supersession as `MODIFY` of the predecessor's `effective_to` and `status`.
  `approved_by` is set on every row an approval writes. Reasons are never recorded.
- **P. Reads are tenant-wide.** `authority_limit.view` tenant-wide (limits carry no branch): a
  paged list (filters `subject_type`, `role_id`, `user_id`, `operation_class`, `status`) and a
  detail, both `@GatedRead` methods taking the caller.
- **Q. Idempotency.** The limit routes are `@IdempotentMutation(scope = TENANT)` with `iam`'s
  default transaction mode. The adopters' routes are unchanged (`SERIALIZABLE`). A refused act
  commits no idempotency record (`IdempotencyExecutor` completes the record only with a successful
  mutation), so the same `Idempotency-Key` retried after the limit is raised succeeds (Task 9 proves
  it).
- **R. Nothing else moves.** No meter, property, job or catalogue key; `authority_limits_required`
  stays #510/#511's. No new financial write path: the refusal precedes the engine, so
  `FinancialTransactionAtomicityFixture` gains no probe (stated in the PR).

## Global Constraints

- **Base.** Branch `claude/e0-508-authority-limits` in worktree `/home/user/finaxis-e0-508`,
  stacked on #507 (`c3281c1`). Before Task 1: `ls src/main/resources/db/migration | sort -V | tail
  -1` shows `V62__business_calendar.sql`, and the `42000000` block holds `…001`-`…010`
  (`RegulatoryPackPermissionsIntegrationTests` pins it). If not, stop and report.
- **One migration:** `src/main/resources/db/migration/V63__authority_limits.sql`, one transaction,
  `SET LOCAL lock_timeout = '5s'`, `CREATE TABLE` without `IF NOT EXISTS` (V43's precedent), pre-
  and post-conditions in-file, not idempotent except its permission section (`ON CONFLICT DO
  NOTHING`, re-run by its test). No trigger. Never edit `V1`-`V62`.
- **Permission ids and metadata (fixed):**

  | Id | Code | Kind | Scope | Risk | Requires | Module code |
  | --- | --- | --- | --- | --- | --- | --- |
  | `42000000-0000-0000-0000-000000000011` | `authority_limit.view` | `VIEW` | `TENANT` | `LOW` | | `iam` |
  | `42000000-0000-0000-0000-000000000012` | `authority_limit.propose` | `MUTATION` | `TENANT` | `HIGH` | `authority_limit.view` | `iam` |
  | `42000000-0000-0000-0000-000000000013` | `authority_limit.approve` | `MUTATION` | `TENANT` | `HIGH` | `authority_limit.view` | `iam` |

- **Catalogue after `V63`:** 110 codes (25 `VIEW`, 3 `CONTEXT`, 82 `MUTATION`; 21 `PLATFORM`, 89
  `TENANT`), 109 `ACTIVE`; the E0 block `…001`-`…013`.
- **Package layout (main and test):** port `com.finaxis.platform.common.authority`; pure rule and
  vocabulary `com.finaxis.platform.iam.domain` (`AuthorityLimitModel.kt`,
  `AuthorityLimitAuditActions.kt`, `AuthorityLimitRule.kt`); application
  `com.finaxis.platform.iam.application.authority`; store
  `com.finaxis.platform.iam.adapter.outbound.persistence`; web
  `com.finaxis.platform.iam.adapter.inbound.web`; accounting guard
  `com.finaxis.platform.accounting.application.AuthorityLimitGuard`.
- **Route** (`ApiPaths.Routes.AUTHORITY_LIMITS = "$TENANT/authority-limits"` and its absolute
  twin `ApiPaths.AUTHORITY_LIMITS`):

  | Method and path (under `/api/v1`) | Service gate | Body | Answer |
  | --- | --- | --- | --- |
  | `GET /tenant/authority-limits?subject_type&role_id&user_id&operation_class&status&page&size` | `authority_limit.view` | | `200` page |
  | `GET /tenant/authority-limits/{limit_id}` | same | | `200` |
  | `POST /tenant/authority-limits` | `authority_limit.propose` | `{subject_type, role_id?, user_id?, operation_class, currency_code, max_amount, effective_from, effective_to?}` | `201` |
  | `POST /tenant/authority-limits/{limit_id}/approve` | `authority_limit.approve` | none | `200` |
  | `POST /tenant/authority-limits/{limit_id}/reject` | `authority_limit.approve` | `{reason}` | `200` |
  | `POST /tenant/authority-limits/{limit_id}/withdraw` | `authority_limit.propose` | none | `200` |

  Mutations carry `@PreAuthorize("hasAuthority('<code>')")` (the `RoleAssignmentController`
  pattern) and `@IdempotentMutation(scope = IdempotencyScopeKind.TENANT)`; GETs carry no
  `@PreAuthorize` and call only `@GatedRead` methods. Lists are ordered `proposed_at DESC, id DESC`,
  `page` default 0, `size` default 25, max 100. JSON `snake_case`; dates `dd-MM-yyyy`; instants
  ISO-8601 offset; `max_amount` a decimal string.
- **Error codes** (all in `AuthorityLimitErrors`, `iam.application.authority`, except the last):

  | Code | Exception (status) |
  | --- | --- |
  | `iam.authority_limit_platform_organisation` | `ForbiddenOperationException` (403) |
  | `iam.authority_limit_subject_invalid` | `InvalidOperationException` (422) |
  | `iam.authority_limit_role_archived` | `ConflictException` (409) |
  | `iam.authority_limit_user_not_member` | `InvalidOperationException` (422) |
  | `iam.authority_limit_currency_not_functional` | `InvalidOperationException` (422) |
  | `iam.authority_limit_amount_invalid` | `InvalidOperationException` (422) |
  | `iam.authority_limit_window_invalid` | `InvalidOperationException` (422) |
  | `iam.authority_limit_effective_from_past` | `InvalidOperationException` (422) |
  | `iam.authority_limit_business_date_missing` | `ConflictException` (409) |
  | `iam.authority_limit_starts_before_predecessor` | `InvalidOperationException` (422) |
  | `iam.authority_limit_pending_exists` | `ConflictException` (409) |
  | `iam.authority_limit_not_pending` | `ConflictException` (409) |
  | `iam.authority_limit_self_decision` | `ForbiddenOperationException` (403) |
  | `iam.authority_limit_not_proposer` | `ForbiddenOperationException` (403) |
  | `iam.authority_limit_reason_required` | `InvalidOperationException` (422) |
  | `iam.authority_limit_reason_too_long` | `InvalidOperationException` (422) |
  | `accounting.authority_limit_exceeded` (`PostingErrorCodes`) | `ForbiddenOperationException` (403) |

  A limit not found is `ResourceNotFoundException()` (404). Details never echo an amount, a date or
  an id. A reason is 1-500 code points with one non-whitespace character.
- **Audit actions** (`object AuthorityLimitAuditActions` in a file **named
  `AuthorityLimitAuditActions.kt`**: the HIGH-risk scanner resolves constants only from files
  whose name ends in `AuditActions`): `PROPOSE = "authority_limit.propose"`, `APPROVE =
  "authority_limit.approve"`, `REJECT = "authority_limit.reject"`, `WITHDRAW =
  "authority_limit.withdraw"`, `RESOURCE = "AUTHORITY_LIMIT"`. Severity `HIGH`.
- **Identifiers:** database defaults read back with `.returning(...)`; no `uuidV7()` in production
  code; tests use `uuidV7()`.
- **Tests:** integration classes use `@Import(PostgresTestConfiguration::class) @SpringBootTest`
  (`@AutoConfigureMockMvc` for routes) and `TenantAdminOrganisationFixture` (tenants are `KE`,
  functional currency `KES`, zone `Africa/Nairobi`); a second person is a second
  `grantTenantAdmin` user, as `BusinessCalendarClosureServiceIntegrationTests.scene()` builds it.
  Service calls that read the request context go through `withRequestContext { }`. Writes the
  application may not do use `IsolatedPostgresDatabase.ownerDsl`.
- **Test-data isolation (shared database):** `authority_limit` is tenant-scoped and has no global
  rows, so every class creates its own tenants and asserts only on them; label prefixes are
  reserved per task: Task 1 `AL-SCHEMA`, Task 2 `V63-` (the migration test's tenants), Task 4
  `AL-STORE`, Task 5 `AL-RESOLVE`, Tasks 6-7 `AL-SVC`, Task 8 `AL-MJ` and `AL-REV`, Task 9
  `AL-API`. Amounts: limits and journals in `KES`; the currency-mismatch cases use the literal
  `TZS` and never write a `TZS` row. A test that moves a tenant's business date uses a fresh tenant.
  Audit assertions filter by the test's own organisation id and resource id.
- **Quality:** zero compiler or Gradle warnings; Detekt zero findings (split rather than
  suppress); KDoc on every public production class and function; lines at most 100. **Do not run
  `./gradlew qualityGate`**: the controller runs it. Run only the focused commands each task names.
- **Commits:** each task commits with a conventional message ending in
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`. The controller squashes
  to one commit, `feat(iam): authority limits per role and user (#508)`.
- **Out of scope:** teller and disbursement classes (E4, E6); an act that ends a limit with no
  successor (O3); an escalation queue; reading `authority_limits_required`; a route that shows a
  user's effective limit; a meter.

## Review Focus

1. **Resolution wrong** (a user limit not replacing role limits, the lowest role limit applied
   instead of the highest, a branch-scoped role counted for another branch or a suspended branch,
   an inactive role, assignment or membership counted, a superseded limit read outside its window,
   a future limit read today). Pinned by Task 3's rule tests and Task 5's resolver tests.
2. **A refusal leaking the amount** (an amount, limit or currency in the `DENIED` row, the detail
   or a log line) or not naming the class. Pinned by Task 8's `the DENIED row names the class and
   holds no amount` with `AccountingAuditScan`.
3. **Behaviour changed for a tenant with no limits** (an extra refusal, an extra audit row, a lock,
   a changed journal). Pinned by Task 8's regression tests and the unchanged manual-journal and
   reversal suites.
4. **The second-person and self rules bypassed** (proposer approving, another person withdrawing,
   an approver lifting their own or their role's limit without `user.assign_self`). Pinned by
   Task 7.
5. **Supersession breaking the window rules** (two limits in force on one date, a successor
   starting on or before its predecessor, a limit made retroactive). Pinned by Task 7 and the
   exclusion constraint test of Task 1.

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/resources/db/migration/V63__authority_limits.sql` | 1, 2 | Table and grant (1); permissions (2) |
| `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt` | 1 | The narrowed table |
| `src/test/kotlin/com/finaxis/platform/foundation/{ApplicationRolePrivilegesTests,ApplicationRoleMigrationTests,FoundationApplicationTables}.kt` | 1 | Privileges, `LATEST_VERSION = "63"`, table list |
| `src/test/kotlin/com/finaxis/platform/iam/schema/AuthorityLimitSchemaIntegrationTests.kt` | 1 | Constraints |
| `src/test/kotlin/com/finaxis/platform/foundation/AuthorityLimitPermissionMigrationTests.kt` | 2 | Grants, re-run |
| `PermissionCatalogueMetadataTests`, `FoundationSeedDataTests`, `JooqIamPermissionQueriesTests`, `RegulatoryPackPermissionsIntegrationTests`, `HighRiskOperationAuditCoverageTests` | 2 | Counts, the block, the HIGH mapping |
| `src/main/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitModel.kt`, `AuthorityLimitAuditActions.kt` | 2 | Statuses, subject types, permission codes, audit actions |
| `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitAudit.kt` | 2 | Audit rows (call sites for the HIGH codes) |
| `src/main/kotlin/com/finaxis/platform/common/authority/AuthorityLimits.kt` + `src/main/java/com/finaxis/platform/common/authority/package-info.java` | 3 | The port |
| `src/main/java/com/finaxis/platform/{accounting,iam}/package-info.java` | 3 | `common::authority` |
| `src/main/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitRule.kt` | 3 | Pure resolution |
| `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitPorts.kt` | 4 | Store port and models |
| `src/main/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqAuthorityLimitStore.kt` | 4 | jOOQ adapter |
| `src/test/kotlin/com/finaxis/platform/iam/support/AuthorityLimitRows.kt` | 4 | Test rows |
| `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitResolver.kt` | 5 | Port implementation |
| `src/main/kotlin/com/finaxis/platform/iam/application/authority/{AuthorityLimitService,AuthorityLimitErrors,AuthorityLimitChangeRecorder}.kt` | 6, 7 | Acts, reads, errors, change rows |
| `src/main/kotlin/com/finaxis/platform/accounting/application/{AuthorityLimitGuard,AccountingControls,AccountingAuditCommands}.kt`, `posting/PostingErrorCodes.kt`, `manual/ManualJournalService.kt`, `ledger/JournalReversalService.kt` | 8 | Adopters |
| `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt`, `iam/adapter/inbound/web/AuthorityLimitController.kt`, `dto/AuthorityLimitApiDtos.kt` | 9 | Routes |
| `CLAUDE.md`, ERD, ADR 0060, `docs/api/foundation-api.md`, `docs/security/authorization-model.md`, `docs/security/accounting-authorization.md`, `docs/architecture/audit-logging.md` | 10 | Documentation |

---

### Task 1: The table and its grant (`V63`, first half)

**Files:**
- Create: `src/main/resources/db/migration/V63__authority_limits.sql`
- Modify: `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt`,
  `ApplicationRoleMigrationTests.kt`, `FoundationApplicationTables.kt`
- Create: `src/test/kotlin/com/finaxis/platform/iam/schema/AuthorityLimitSchemaIntegrationTests.kt`

**Interfaces:**
- Consumes: `V42`'s `${app-role}` placeholder; `role (organisation_id, id)` unique key
  (`uq_role_organisation_id`); `user_account (id)`; `btree_gist` in schema `extensions` (`V6`).
- Produces: table `public.authority_limit` and the generated jOOQ `AUTHORITY_LIMIT` (Task 4).

- [ ] **Step 1: Write the failing tests.**
  - `ApplicationRoleMigrationTests.LATEST_VERSION = "63"`.
  - `FoundationApplicationTables`: add `"authority_limit"` in alphabetical place; its KDoc gains
    "`V63` the authority limits".
  - `ApplicationRolePrivilegesTests`: in `EXPECTED`, `authority_limit` holds `SELECT, INSERT`; add
    it to the column-ACL set; in `COLUMN_UPDATES`: `authority_limit` → `decided_at, decided_by,
    decision_reason, effective_to, row_version, status, updated_at, updated_by`.
  - `AuthorityLimitSchemaIntegrationTests` (application `DSLContext`, so inserts run as the
    application role; organisation, its `TENANT_ADMIN` role id and two admin users from
    `TenantAdminOrganisationFixture`, prefix `AL-SCHEMA`). Each refusal asserts the constraint name
    in the `DataIntegrityViolationException` message. A small private `insert(...)` builder sets
    every NOT NULL column (`proposed_at = now()`, `created_at`, `updated_at`):

```kotlin
@Test fun `subject_key is the role or the user and the subject shape is checked`()
// ROLE with role_id -> subject_key = role_id; USER with user_id -> subject_key = user_id;
// ROLE with user_id set too, USER without user_id, 'GROUP' -> chk_authority_limit_subject
@Test fun `class, currency, amount and window are checked`()
// 'journal_approve' -> chk_authority_limit_operation_class; 'kes' -> chk_authority_limit_currency;
// -1 -> chk_authority_limit_amount; effective_to before effective_from -> chk_authority_limit_window
@Test fun `one pending request per subject, class and currency`()
// two PENDING same key -> uq_authority_limit_pending; another currency or class -> succeeds
@Test fun `approved windows of one subject, class and currency never overlap`()
// APPROVED [2099-01-01, open) then APPROVED [2099-06-01, open) -> ex_authority_limit_no_overlap;
// the first as SUPERSEDED to 2099-05-31, then the second -> succeeds;
// a REJECTED row on the same dates -> succeeds (outside the exclusion predicate)
@Test fun `a superseded limit is closed and the decision shapes hold`()
// SUPERSEDED without effective_to -> chk_authority_limit_superseded_closed;
// APPROVED with decided_by = proposed_by -> chk_authority_limit_second_actor;
// WITHDRAWN with decided_by <> proposed_by -> chk_authority_limit_withdrawn_by_proposer;
// REJECTED without decision_reason, APPROVED with one -> chk_authority_limit_decision_reason;
// PENDING with decided_at -> chk_authority_limit_decision
@Test fun `a limit names a role of its own organisation`()
// another tenant's role id -> fk_authority_limit_role; an unknown user id -> fk_authority_limit_user
@Test fun `the application role cannot rewrite the subject, class, currency, amount or start`()
// UPDATE max_amount / currency_code / effective_from / role_id / proposed_by, and DELETE
// -> DataAccessException with SQLSTATE 42501; UPDATE effective_to and status -> succeeds
```

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests '*AuthorityLimitSchemaIntegrationTests'
  --tests '*ApplicationRolePrivilegesTests' --tests '*ApplicationRoleMigrationTests'`
  Expected: FAIL (no `V63`; jOOQ table unresolved; latest version `62`).

- [ ] **Step 3: Write the first half of `V63`.** Header comment naming #508, ADR 0060 D10, W5,
  Q11, Q12, the ERD sections, "no trigger", "one transaction, 5 s lock timeout", "not idempotent
  except the permission section". Pre-condition `DO` block (copy `V62`'s): the app role exists;
  `public.authority_limit` does not; `…010` is `business_calendar.approve` (`V62`); none of
  `…011`-`…013` nor the three codes exists; `PLATFORM_SUPER_ADMIN` (`50000000-…-001`) exists.
  Then:

```sql
CREATE TABLE public.authority_limit (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    subject_type TEXT NOT NULL,
    role_id UUID,
    user_id UUID,
    subject_key UUID NOT NULL GENERATED ALWAYS AS (COALESCE(role_id, user_id)) STORED,
    operation_class TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    max_amount NUMERIC(23, 6) NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_authority_limit_guid UNIQUE (guid),
    CONSTRAINT uq_authority_limit_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_authority_limit_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_authority_limit_role
        FOREIGN KEY (organisation_id, role_id) REFERENCES public.role (organisation_id, id),
    CONSTRAINT fk_authority_limit_user FOREIGN KEY (user_id) REFERENCES public.user_account (id),
    CONSTRAINT chk_authority_limit_subject CHECK (
        (subject_type = 'ROLE' AND role_id IS NOT NULL AND user_id IS NULL)
        OR (subject_type = 'USER' AND user_id IS NOT NULL AND role_id IS NULL)),
    CONSTRAINT chk_authority_limit_operation_class
        CHECK (operation_class ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    CONSTRAINT chk_authority_limit_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_authority_limit_amount CHECK (max_amount >= 0),
    CONSTRAINT chk_authority_limit_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_authority_limit_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_authority_limit_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_authority_limit_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_authority_limit_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED') OR decided_by <> proposed_by),
    CONSTRAINT chk_authority_limit_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_authority_limit_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_authority_limit_version CHECK (row_version >= 0),
    CONSTRAINT ex_authority_limit_no_overlap EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        subject_key extensions.gist_uuid_ops WITH =,
        operation_class extensions.gist_text_ops WITH =,
        currency_code extensions.gist_bpchar_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_authority_limit_pending
    ON public.authority_limit (organisation_id, subject_key, operation_class, currency_code)
    WHERE status = 'PENDING';
CREATE INDEX idx_authority_limit_lookup
    ON public.authority_limit (organisation_id, operation_class, subject_key, effective_from DESC)
    WHERE status IN ('APPROVED', 'SUPERSEDED');
```

  Then `COMMENT ON TABLE` (opt-in per tenant, D10; a change is a successor, never an update of
  the amount) and on `subject_key`; the grant `DO` block: `REVOKE ALL … FROM %I`, `GRANT SELECT,
  INSERT`, `GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason,
  updated_at, updated_by, row_version)`; and a post-condition `DO` block asserting exactly that
  grant (copy `V62`'s per-table block). If `gist_text_ops` or `gist_bpchar_ops` is not found
  (the ADR's unverified assumption), stop and report; do not change the column types.
  `NarrowedTablePrivileges`: add `"authority_limit" to setOf(...)` with the eight columns.

- [ ] **Step 4: Run the tests of Step 2.** Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): authority_limit table and its narrowed grant (#508)`.

---

### Task 2: The permissions, the audit vocabulary and the audit helper (`V63`, second half)

**Files:**
- Modify: `src/main/resources/db/migration/V63__authority_limits.sql` (append)
- Create: `src/main/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitModel.kt`,
  `src/main/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitAuditActions.kt`,
  `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitAudit.kt`
- Create: `src/test/kotlin/com/finaxis/platform/foundation/AuthorityLimitPermissionMigrationTests.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitAuditTests.kt`
- Modify: `PermissionCatalogueMetadataTests` (`CATALOGUE_SIZE = 110`, message "110 codes", kind and
  scope counts), `FoundationSeedDataTests` (`EXPECTED_CATALOGUE_SIZE = 110`),
  `JooqIamPermissionQueriesTests` (`110`, comment), `RegulatoryPackPermissionsIntegrationTests`
  (block `…001`-`…013`), `HighRiskOperationAuditCoverageTests` (two map entries)

**Interfaces:**
- Consumes: Task 1's table; `AuditService.record` / `recordIndependently`.
- Produces (`iam.domain`):

```kotlin
enum class AuthorityLimitStatus { PENDING, APPROVED, REJECTED, WITHDRAWN, SUPERSEDED }
enum class AuthoritySubjectType { ROLE, USER }
object AuthorityLimitPermissions {
    const val VIEW = "authority_limit.view"
    const val PROPOSE = "authority_limit.propose"
    const val APPROVE = "authority_limit.approve"
}
object AuthorityLimitAuditActions {
    const val PROPOSE = "authority_limit.propose"
    const val APPROVE = "authority_limit.approve"
    const val REJECT = "authority_limit.reject"
    const val WITHDRAW = "authority_limit.withdraw"
    const val RESOURCE = "AUTHORITY_LIMIT"
}
```

- Produces (`iam.application.authority`), used by Tasks 6-7. **Create
  `AuthorityLimitPorts.kt` in this task holding only the `AuthorityLimit` data class** exactly as
  Task 4 lists it (Task 4 adds the rest of the file):

```kotlin
@Component
class AuthorityLimitAudit(private val auditService: AuditService) {
    /** One HIGH SUCCESS row: status, subjectType, operationClass (+ extra), subjectUserId. */
    fun recorded(action: String, actorId: UUID, limit: AuthorityLimit,
                 extra: Map<String, Any?> = emptyMap())
    /** One HIGH DENIED row through recordIndependently, reason = the refusal code. */
    fun refused(action: String, actorId: UUID, organisationId: UUID, limitId: UUID?, code: String)
}
```

  Metadata keys: `status`, `subjectType`, `operationClass`, `supersededLimitId`, `reasonLength`.

- [ ] **Step 1: Write the failing tests.**
  - `AuthorityLimitPermissionMigrationTests` (copy `BusinessCalendarPermissionMigrationTests`,
    `MIGRATION = "db/migration/V63__authority_limits.sql"`, tenants labelled `V63-`):
    `each code is seeded with its id, kind, scope, risk, module and view` (the table above);
    `a seeded tenant administrator and the local administrator receive all three codes`;
    `the platform super admin holds all three codes`;
    `no other seeded role holds an authority limit code` (`ACCOUNTING_APPROVER` named in the
    message: Q12); `a second run changes nothing` (re-runs the section from its first `INSERT INTO
    permission (` to the end).
  - The count tests above, and in `HighRiskOperationAuditCoverageTests.auditedActionByPermission`
    add `"authority_limit.approve" to "authority_limit.approve"` and
    `"authority_limit.propose" to "authority_limit.propose"` (alphabetical place).
    **Do not touch `pendingEnforcement` or `MAXIMUM_PENDING_ENFORCEMENT`.**
  - `AuthorityLimitAuditTests` (unit, a recording `AuditEventRepository` as other audit unit
    tests do, or MockK on `AuditService` if that is the local pattern): a `USER` limit's row has
    `subjectUserId` = the user and no `max_amount`, currency or date value anywhere in the
    command's `metadata`, `reason`, `before`, `after`; a `ROLE` limit's row has no
    `subjectUserId`; `refused` uses `recordIndependently`, outcome `DENIED`, severity `HIGH`,
    `reason` = the code.

- [ ] **Step 2: Run them to verify they fail.**
  Run: `./gradlew test --tests '*AuthorityLimitPermissionMigrationTests'
  --tests '*PermissionCatalogueMetadataTests' --tests '*FoundationSeedDataTests'
  --tests '*JooqIamPermissionQueriesTests' --tests '*RegulatoryPackPermissionsIntegrationTests'
  --tests '*HighRiskOperationAuditCoverageTests' --tests '*AuthorityLimitAuditTests'`
  Expected: FAIL.

- [ ] **Step 3: Append the permission section to `V63`** (copy `V62`'s, three codes, ids and
  metadata from the Global Constraints table, descriptions naming ADR 0060 W5/Q11/Q12):
  `INSERT INTO permission … ON CONFLICT DO NOTHING`; `permission_view_requirement` for the two
  mutations → `authority_limit.view`; `role_permission` for `PLATFORM_SUPER_ADMIN` (all three);
  `role_permission` for every seeded `TENANT_ADMIN` outside `PLATFORM` and the bootstrap
  `local-admin` (`22222222-…`) (all three). Post-conditions: three codes seeded with that metadata,
  exactly two view requirements, the super admin holds three, every tenant administrator holds
  three, and no grant of the three sits on any other role.
- [ ] **Step 4: Write the domain files and `AuthorityLimitAudit`** (KDoc citing decision O: no
  values in `audit_event`, ADR 0007/#366's reason). `AuthorityLimitAudit` holds a field named
  `auditService` and references `AuthorityLimitAuditActions.PROPOSE` and `.APPROVE` in KDoc-free
  code (for example a `require(action in ACTIONS)` set built from all four constants), so the
  HIGH-risk scan finds both call sites.
- [ ] **Step 5: Run the tests of Step 2.** Expected: PASS.
- [ ] **Step 6: Commit** `feat(iam): authority limit permissions and audit rows (#508)`.

---

### Task 3: The port and the pure resolution rule

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/common/authority/AuthorityLimits.kt`,
  `src/main/java/com/finaxis/platform/common/authority/package-info.java`
- Modify: `src/main/java/com/finaxis/platform/accounting/package-info.java`,
  `src/main/java/com/finaxis/platform/iam/package-info.java` (add `"common::authority"`, sorted)
- Create: `src/main/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitRule.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/domain/AuthorityLimitRuleTests.kt`

**Interfaces:**
- Produces (`common.authority`, `@NamedInterface("authority")`, KDoc citing ADR 0060 D10, W5,
  Q11 and decision B):

```kotlin
/** The acts a limit can govern (W5). E4 and E6 add theirs; a value is never renamed. */
enum class AuthorityOperationClass { JOURNAL_APPROVE, JOURNAL_REVERSE }

/** W5's three answers; only OVER refuses (decision C). */
enum class AuthorityLimitOutcome { WITHIN, OVER, NONE_CONFIGURED }

/**
 * One act to judge: [amount] is the act's functional amount (>= 0) in [currencyCode], the
 * tenant's functional currency (Q11); [branchId] is the act's branch, null for a tenant-level act.
 */
data class AuthorityLimitQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val branchId: UUID?,
    val operationClass: AuthorityOperationClass,
    val amount: BigDecimal,
    val currencyCode: String,
)

/** Amount authority beside permission codes (W5). Joins the caller's transaction (MANDATORY). */
interface AuthorityLimits {
    fun check(query: AuthorityLimitQuery): AuthorityLimitOutcome
}
```

- Produces (`iam.domain`):

```kotlin
/** Q11: a user limit replaces role limits; otherwise the highest role limit; else none. */
object AuthorityLimitRule {
    fun resolve(
        amount: BigDecimal,
        userLimit: BigDecimal?,
        roleLimits: Collection<BigDecimal>,
    ): AuthorityLimitOutcome
}
```

- [ ] **Step 1: Write the failing tests** (`AuthorityLimitRuleTests`, pure):

```kotlin
@Test fun `no user limit and no role limit is none configured`()
@Test fun `a user limit replaces role limits, lower or higher`()
// user 100 with role 1000, amount 500 -> OVER; user 1000 with role 100, amount 500 -> WITHIN
@Test fun `the highest of several role limits applies (Q11)`()
// roles 100, 5000, 300; amount 4000 -> WITHIN; amount 6000 -> OVER
@Test fun `an amount equal to the limit is within, at any scale`()
// limit 100.000000, amount 100 -> WITHIN; amount 100.000001 -> OVER
@Test fun `a zero limit admits only a zero amount`()
@Test fun `a negative amount is a programming error`()   // IllegalArgumentException
```

  Plus a Modulith check: run the existing module verification test (find it with `grep -rl
  "ApplicationModules.of" src/test`).
- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitRuleTests'` and the Modulith test.
  Expected: FAIL (types missing).
- [ ] **Step 3: Implement.** The rule is three lines of `when`; KDoc names Q11 and the rejected
  "lowest" option, and says a flip of O1 is this function and its tests only.
- [ ] **Step 4: Run the tests of Step 2.** Expected: PASS (Modulith accepts `common::authority`).
- [ ] **Step 5: Commit** `feat(common): authority limit port and resolution rule (#508)`.

---

### Task 4: The store

**Files:**
- Create/extend: `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitPorts.kt`
- Create: `src/main/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqAuthorityLimitStore.kt`
- Create: `src/test/kotlin/com/finaxis/platform/iam/support/AuthorityLimitRows.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqAuthorityLimitStoreIntegrationTests.kt`

**Interfaces:**
- Produces (`iam.application.authority`):

```kotlin
data class AuthorityLimit(
    val id: UUID, val organisationId: UUID, val subjectType: AuthoritySubjectType,
    val roleId: UUID?, val userId: UUID?, val operationClass: AuthorityOperationClass,
    val currencyCode: String, val maxAmount: BigDecimal, val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?, val status: AuthorityLimitStatus, val proposedBy: UUID,
    val proposedAt: Instant, val decidedBy: UUID?, val decidedAt: Instant?,
    val decisionReason: String?, val rowVersion: Long,
) { val subjectKey: UUID get() = roleId ?: requireNotNull(userId) }

data class NewAuthorityLimit(
    val organisationId: UUID, val subjectType: AuthoritySubjectType, val roleId: UUID?,
    val userId: UUID?, val operationClass: AuthorityOperationClass, val currencyCode: String,
    val maxAmount: BigDecimal, val effectiveFrom: LocalDate, val effectiveTo: LocalDate?,
    val proposedBy: UUID,
)

data class AuthorityLimitFilter(
    val organisationId: UUID, val subjectType: AuthoritySubjectType? = null,
    val roleId: UUID? = null, val userId: UUID? = null,
    val operationClass: AuthorityOperationClass? = null,
    val status: AuthorityLimitStatus? = null, val page: Int = 0, val size: Int = 25,
)

/** A limit in force for one subject, as the resolver reads it. */
data class LimitInForce(val subjectType: AuthoritySubjectType, val subjectKey: UUID,
                        val maxAmount: BigDecimal)

interface AuthorityLimitStore {
    /** Inserts a PENDING row (status, proposed_at, created_* and updated_* set here). */
    fun insert(limit: NewAuthorityLimit): AuthorityLimit       // DuplicateKeyException on pending
    fun findById(organisationId: UUID, id: UUID): AuthorityLimit?
    fun lockById(organisationId: UUID, id: UUID): AuthorityLimit?          // FOR UPDATE
    /** The APPROVED row of the key with the greatest effective_from, FOR UPDATE; null if none. */
    fun lockLatestApproved(organisationId: UUID, subjectKey: UUID,
                           operationClass: AuthorityOperationClass, currencyCode: String,
    ): AuthorityLimit?
    /** Unlocked variant for propose-time feedback. */
    fun latestApproved(organisationId: UUID, subjectKey: UUID,
                       operationClass: AuthorityOperationClass, currencyCode: String,
    ): AuthorityLimit?
    /** Guarded: UPDATE … WHERE id AND status = 'PENDING'; false when it moved. */
    fun decide(organisationId: UUID, id: UUID, to: AuthorityLimitStatus, actorId: UUID,
               reason: String?): Boolean
    /** Guarded: status APPROVED -> SUPERSEDED with effective_to; false when it moved. */
    fun supersede(organisationId: UUID, id: UUID, effectiveTo: LocalDate, actorId: UUID): Boolean
    fun search(filter: AuthorityLimitFilter): List<AuthorityLimit>
    fun count(filter: AuthorityLimitFilter): Long
    /** APPROVED/SUPERSEDED rows whose window holds [onDate], for the user and the roles. */
    fun limitsInForce(organisationId: UUID, operationClass: AuthorityOperationClass,
                      currencyCode: String, onDate: LocalDate, userId: UUID,
                      roleIds: Collection<UUID>): List<LimitInForce>
    /**
     * The role ids [userId] holds at the act's scope (decision F): ACTIVE membership, ACTIVE
     * assignment, ACTIVE role; TENANT scope, or BRANCH scope on [branchId] while it is ACTIVE.
     */
    fun heldRoleIds(organisationId: UUID, userId: UUID, branchId: UUID?): Set<UUID>
    /** The tenant's functional currency (organisation.base_currency_code). */
    fun functionalCurrencyOf(organisationId: UUID): String?
}
```

  Every query names `public.` tables through jOOQ (no hand-written SQL). `decide` writes
  `decided_by`, `decided_at = currentOffsetDateTime()`, `decision_reason`, `updated_*` and
  `row_version + 1`; `supersede` writes `status`, `effective_to`, `updated_*`, `row_version + 1`
  only (the grant allows nothing else; the predecessor keeps its own approver).
- Produces (test): `AuthorityLimitRows(dsl)` with `approved(org, subject, class, amount, from,
  to = null, proposedBy, decidedBy)` and `pending(...)` writing through the application
  `DSLContext` (Tasks 5, 7, 8 reuse it).

- [ ] **Step 1: Write the failing tests** (`JooqAuthorityLimitStoreIntegrationTests`, prefix
  `AL-STORE`):

```kotlin
@Test fun `insert returns the pending row and a second pending is a duplicate key`()
@Test fun `decide moves only a pending row`()            // second decide -> false
@Test fun `supersede closes an approved row and refuses any other status`()
@Test fun `latest approved is the latest-starting approved row of the key`()
@Test fun `limits in force respect the window, the status and the subject`()
// SUPERSEDED to 2099-05-31 read on 2099-05-31 and not on 2099-06-01; PENDING never;
// a row of another class, currency, user or role never
@Test fun `held roles follow membership, assignment, role and branch status`()
// tenant-scope ACTIVE counts; branch-scope counts only for its branch and only while ACTIVE;
// INACTIVE/REVOKED assignment, DISABLED role, SUSPENDED membership do not; branchId null -> tenant
// scope only
@Test fun `search pages a tenant's limits newest first and never another tenant's`()
```

- [ ] **Step 2: Run** `./gradlew test --tests '*JooqAuthorityLimitStoreIntegrationTests'`.
  Expected: FAIL.
- [ ] **Step 3: Implement** the port and the adapter (copy the shape of
  `JooqBusinessCalendarClosureStore`; the held-role query mirrors
  `JooqPermissionResolutionQueries.rolePermissionCodes`' joins plus the branch-status join of
  `grantsByScope`).
- [ ] **Step 4: Run the tests of Step 2.** Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): authority limit store (#508)`.

---

### Task 5: The resolver (the port's implementation)

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitResolver.kt`
- Create: `src/test/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitResolverIntegrationTests.kt`

**Interfaces:**
- Consumes: `AuthorityLimitStore` (Task 4), `AuthorityLimitRule` (Task 3),
  `com.finaxis.platform.lifecycle.application.BusinessDateStore.current`.
- Produces: `@Component class AuthorityLimitResolver(...) : AuthorityLimits`, its `check`
  annotated `@Transactional(propagation = Propagation.MANDATORY)`:
  1. `require(query.amount.signum() >= 0)`;
  2. `require(query.currencyCode == store.functionalCurrencyOf(org))` (decision E);
  3. date = `businessDates.current(org)?.businessDate ?: return NONE_CONFIGURED` (decision G);
  4. `roles = store.heldRoleIds(org, actor, branch)`;
  5. `rows = store.limitsInForce(org, class, currency, date, actor, roles)`;
  6. `AuthorityLimitRule.resolve(amount, rows.firstOrNull { USER }?.maxAmount,
     rows.filter { ROLE }.map { it.maxAmount })`.

- [ ] **Step 1: Write the failing tests** (prefix `AL-RESOLVE`; each test calls `check` inside
  `TransactionTemplate.execute`; rows from `AuthorityLimitRows`; the tenant's business date read
  once and used as the window):

```kotlin
@Test fun `a tenant with no limit answers none configured`()
@Test fun `a user limit overrides a higher role limit`()
@Test fun `the highest of the actor's role limits applies`()
@Test fun `a branch role limit counts only for an act on that branch`()
@Test fun `a limit for another class, a future limit and a pending one do not count`()
@Test fun `a superseded limit counts inside its closed window only`()   // move business date
@Test fun `a currency other than the functional one is a programming error`()  // TZS
@Test fun `check outside a transaction is refused`()  // IllegalTransactionStateException
```

- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitResolverIntegrationTests'`.
  Expected: FAIL.
- [ ] **Step 3: Implement** with KDoc citing decisions C, E, F, G and H.
- [ ] **Step 4: Run the tests of Step 2.** Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): resolve authority limits for an act (#508)`.

---

### Task 6: The service: propose, withdraw, reads and change rows

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitService.kt`,
  `AuthorityLimitErrors.kt`, `AuthorityLimitChangeRecorder.kt`
- Create: `src/test/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitServiceIntegrationTests.kt`

**Interfaces:**
- Consumes: `lifecycle.PermissionGuard`, `lifecycle.TenantCaller`, `BusinessDateStore`,
  `IamAdministrationPersistence` (`findRole`, `lockRole`, `membership`, `membershipIdsWithRole`),
  `AuthorityLimitStore`, `AuthorityLimitAudit`, `ConfigurationChangeRecorder`, `AuditService`.
- Produces:

```kotlin
data class ProposeAuthorityLimitCommand(
    val caller: TenantCaller, val subjectType: AuthoritySubjectType, val roleId: UUID?,
    val userId: UUID?, val operationClass: AuthorityOperationClass, val currencyCode: String,
    val maxAmount: BigDecimal, val effectiveFrom: LocalDate, val effectiveTo: LocalDate?,
)
data class AuthorityLimitDecisionCommand(val caller: TenantCaller, val limitId: UUID,
                                         val reason: String? = null)
data class AuthorityLimitPage(val items: List<AuthorityLimit>, val totalItems: Long)

@Service class AuthorityLimitService(...) {
    @Transactional fun propose(command: ProposeAuthorityLimitCommand): AuthorityLimit
    @Transactional fun withdraw(command: AuthorityLimitDecisionCommand): AuthorityLimit
    // approve and reject are added by Task 7
    @GatedRead @Transactional(readOnly = true)
    fun search(caller: TenantCaller, filter: AuthorityLimitFilter): AuthorityLimitPage
    @GatedRead @Transactional(readOnly = true)
    fun get(caller: TenantCaller, limitId: UUID): AuthorityLimit
}
```

  `AuthorityLimitChangeRecorder` (copy `BusinessCalendarChangeRecorder`): `proposed(actor, limit)`
  (ADD rows, decision O's order), `statusChanged(actor, from, limit, approvedBy)`,
  `superseded(actor, before, after)` (MODIFY `effective_to` and `status`, `approvedBy = actor`).
  Module `"iam"`, entity `"AUTHORITY_LIMIT"`, table `"authority_limit"`.

  Propose order: platform organisation refused; `requireTenantPermission(PROPOSE)`; subject shape
  (decision M: exactly the id the type names, else `SUBJECT_INVALID`); subject exists in the tenant
  and is not archived / not revoked; self rule (decision L) with `DENIED` row; currency is
  functional; amount admissible (`>= 0`, scale `<= 6`, `precision - scale <= 17`); window; business
  date present and `effective_from >= it`; successor rule against `latestApproved`
  (`effective_from > latest.effectiveFrom` when `latest.effectiveTo` is null or `>=
  effective_from`); insert (`DuplicateKeyException` → `PENDING_EXISTS`); audit; change rows.
  Withdraw: `requireTenantPermission(PROPOSE)`, lock, `PENDING` else `NOT_PENDING`, proposer only
  else `NOT_PROPOSER` (`DENIED` row), `decide(WITHDRAWN)`, audit, change row. Reads:
  `requireTenantPermission(VIEW)` first, then the store; `requireValidPage`.

- [ ] **Step 1: Write the failing tests** (prefix `AL-SVC`; scene = a tenant with two admins,
  maker and checker, a custom role `LIMITED` created through `RoleManagementService` and a member
  holding it):

```kotlin
@Test fun `a maker proposes a role limit and the change log holds its values`()
// PENDING; audit row authority_limit.propose HIGH with no amount; change rows ADD of
// subject_type, role_id, operation_class, currency_code, max_amount '250000.5', effective_from,
// status
@Test fun `a second pending request for the same subject, class and currency is refused`()
@Test fun `a limit in another currency than the functional one is refused`()     // TZS
@Test fun `amount, window and start date are validated`()
// -1, 7 decimals, 18 integer digits -> AMOUNT_INVALID; to < from -> WINDOW_INVALID;
// from < business date -> EFFECTIVE_FROM_PAST
@Test fun `an archived role, a revoked member and a mismatched subject are refused`()
@Test fun `a limit on oneself needs user assign_self`()
// a custom role holding authority_limit.propose (not admin) proposing for itself ->
// MissingPermissionException naming user.assign_self and one DENIED row; an admin succeeds
@Test fun `only the proposer withdraws`()
@Test fun `reads need the view and never show another tenant's limits`()
```

- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitServiceIntegrationTests'`.
  Expected: FAIL.
- [ ] **Step 3: Implement** propose, withdraw and the two reads only (no `TODO`, no stub of
  approve or reject).
- [ ] **Step 4: Run the tests of Step 2.** Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): propose and withdraw authority limits (#508)`.

---

### Task 7: The service: approve, reject and supersession

**Files:**
- Modify: `AuthorityLimitService.kt` (Task 6)
- Create: `src/test/kotlin/com/finaxis/platform/iam/application/authority/AuthorityLimitDecisionIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 6's service; `BusinessDateStore.lockCurrentForPosting` (the `FOR SHARE` read).
- Produces: `@Transactional fun approve(command: AuthorityLimitDecisionCommand): AuthorityLimit`
  and `@Transactional fun reject(command: AuthorityLimitDecisionCommand): AuthorityLimit`.

  Approve order (decisions K, L): `requireTenantPermission(APPROVE)`; `lockById` (404 if none);
  `PENDING` else `NOT_PENDING`; approver ≠ proposer else `SELF_DECISION` (`DENIED`); for a `ROLE`
  subject `lockRole` then holders; self rule (decision L); `lockLatestApproved`; business date
  `lockCurrentForPosting` (missing → `BUSINESS_DATE_MISSING`); `effective_from >= business date`
  else `EFFECTIVE_FROM_PAST`; predecessor rule (`STARTS_BEFORE_PREDECESSOR`); when the predecessor's
  window reaches the successor's start, `supersede(pred, from - 1)` (guarded; false → 409
  `NOT_PENDING`-style stale conflict, reuse `NOT_PENDING`); `decide(APPROVED)` (false →
  `NOT_PENDING`); audit (`supersededLimitId` when one was superseded); change rows (the
  predecessor's two `MODIFY` rows, then the limit's `status`, all `approvedBy = actor`). Reject:
  `requireTenantPermission(APPROVE)`; reason (`REASON_REQUIRED`, `REASON_TOO_LONG`, code points);
  lock; `PENDING`; not proposer (`DENIED`); `decide(REJECTED, reason)`; audit with
  `reasonLength`; change row.

- [ ] **Step 1: Write the failing tests** (prefix `AL-SVC`, its own tenants):

```kotlin
@Test fun `a checker approves and the limit applies from its start`()
// then AuthorityLimits.check (in a transaction) for a holder of the role answers WITHIN / OVER
@Test fun `approving a successor supersedes the limit in force the day before it starts`()
// predecessor SUPERSEDED, effective_to = successor.from - 1; change rows effective_to and status
// with approved_by; audit row metadata supersededLimitId; resolver reads the old amount before
// and the new one from the start (business date moved on a fresh tenant)
@Test fun `a successor starting on or before its predecessor's start is refused`()
@Test fun `a successor after a bounded predecessor that ended earlier supersedes nothing`()
@Test fun `the proposer cannot approve or reject, and each refusal is audited DENIED`()
@Test fun `approving a limit on a role one holds needs user assign_self`()
// custom role with authority_limit.approve held by the approver; the limit names that role ->
// named 403 user.assign_self + DENIED; an admin approver succeeds
@Test fun `a stale request whose start the business date has passed cannot be approved`()
@Test fun `reject needs a reason of at most 500 characters`()
@Test fun `a decided request cannot be decided again`()
```

- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitDecisionIntegrationTests'
  --tests '*AuthorityLimitServiceIntegrationTests'`. Expected: the new class FAILS.
- [ ] **Step 3: Implement.** KDoc on `approve` states the lock order (limit row, role row,
  predecessor row, business date `FOR SHARE`) and that the act side reads without locks
  (decision H).
- [ ] **Step 4: Run the tests of Step 2, then** `./gradlew test --tests
  '*HighRiskOperationAuditCoverageTests'`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): approve and reject authority limits (#508)`.

---

### Task 8: The adopters: manual-journal approval and reversal

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/accounting/application/AuthorityLimitGuard.kt`
- Modify: `AccountingAuditCommands.kt` (key `OPERATION_CLASS = "operationClass"` →
  `FactShape.ENUMERATION_NAME`; `denied(..., facts: Map<String, Any?> = emptyMap())` merged after
  `refusalCode`/`permissionCode`), `AccountingControls.kt` (overload `refuse(attempt, failure,
  facts)`; the private `record` passes facts), `posting/PostingErrorCodes.kt`
  (`AUTHORITY_LIMIT_EXCEEDED`), `manual/ManualJournalService.kt`, `ledger/JournalReversalService.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/accounting/application/AccountingAuditCommandsTests.kt`
  (pinned key set), `application/manual/ManualJournalServiceTests.kt` (constructor: a fake
  `AuthorityLimits` answering `NONE_CONFIGURED`), `AccountingControlsTests.kt` (the overload)
- Create: `src/test/kotlin/com/finaxis/platform/accounting/AuthorityLimitAdoptionIntegrationTests.kt`

**Interfaces:**
- Consumes: `common.authority.AuthorityLimits`; `AccountingControls`; `ControlAttempt`.
- Produces:

```kotlin
@Component
class AuthorityLimitGuard(
    private val limits: AuthorityLimits,
    private val controls: AccountingControls,
) {
    /**
     * Refuses [attempt] with accounting.authority_limit_exceeded when [amount] is over the
     * actor's limit for [operationClass] at [branchId] (W5, decision J); the DENIED row names the
     * class, never the amount. WITHIN and NONE_CONFIGURED return quietly.
     */
    fun requireWithinLimit(
        attempt: ControlAttempt,
        operationClass: AuthorityOperationClass,
        branchId: UUID?,
        amount: BigDecimal,
        functionalCurrencyCode: String,
    )
}
```

  `ManualJournalService` gains `private val authority: AuthorityLimitGuard` (before `telemetry`);
  in `approveInTransaction`'s `underLock`, after `requireSessionOnTheJournalsBranch(current)`:
  `authority.requireWithinLimit(attempt.copy(branchId = current.branchId), JOURNAL_APPROVE,
  current.branchId, debitFunctionalTotal(lines), functionalCurrency)` where lines are
  `journals.findLines(org, current.id)` and the currency is
  `tenants.functionalCurrencyForPosting(org)` (or `functionalCurrencyOf`, whichever the engine
  path already reads under the posting transaction; a null is a 409 the engine raises anyway, so
  skip the check when null). `JournalReversalService` gains `private val authority:
  AuthorityLimitGuard` (before `telemetry`); inside `refusedBeforeEngine { … }` after
  `requireNotDatedBeforeOriginal`: `authority.requireWithinLimit(attempt.copy(branchId =
  journal.branchId), JOURNAL_REVERSE, journal.branchId, journal.totalDebitFunctional,
  journal.functionalCurrencyCode)`.

- [ ] **Step 1: Write the failing tests.**
  - `AccountingAuditCommandsTests`: `operationClass` is allow-listed as an enumeration name;
    `denied` merges facts and still refuses a key outside the list.
  - `AuthorityLimitAdoptionIntegrationTests` (tenants via `ManualJournalFixture` /
    `JournalReversalFixture`, prefixes `AL-MJ`, `AL-REV`; limits via `AuthorityLimitRows`):

```kotlin
@Test fun `a tenant with no limits approves and reverses exactly as before`()
// no DENIED row, journal posted, reversal posted; also a tenant whose only limit is for the
// other class
@Test fun `a checker over their role limit cannot approve, and the draft stays pending`()
// 403 accounting.authority_limit_exceeded; draft PENDING_APPROVAL; no journal_entry, no
// posting_request; JOURNAL counter unchanged
@Test fun `the DENIED row names the class and holds no amount`()
// action journal.approve, outcome DENIED, metadata refusalCode + operationClass=JOURNAL_APPROVE,
// branch id; AccountingAuditScan passes; no digit sequence of the amount or limit in metadata
@Test fun `a second checker whose user limit covers the amount approves it`()
@Test fun `a user limit overrides a higher role limit at approval`()
@Test fun `a reversal over the reverser's limit is refused and the original stays unreversed`()
// operationClass=JOURNAL_REVERSE, resource = original journal id
@Test fun `a branch-scoped role limit governs a journal of its branch only`()
@Test fun `an amount equal to the limit is approved`()
```

  - Then run the unchanged suites: `ManualJournalIntegrationTests`,
    `ManualJournalApprovalAtomicityIntegrationTests`, `JournalReversalIntegrationTests`,
    `JournalReversalControlsIntegrationTests`, `ReversalReplayAuditIntegrationTests`,
    `ManualJournalServiceTests`, `AccountingControlsTests` (the regression proof of D10).
- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitAdoptionIntegrationTests'
  --tests '*AccountingAuditCommandsTests'`. Expected: FAIL.
- [ ] **Step 3: Implement**, then update `ManualJournalServiceTests`' construction.
- [ ] **Step 4: Run** the tests of Step 2 and the suites listed above, plus
  `--tests '*AccountingAuditFreeTextRuleTests' --tests '*AccountingAuditScanCoverageTests'`.
  Expected: PASS.
- [ ] **Step 5: Commit** `feat(accounting): authority limits on journal approval and reversal (#508)`.

---

### Task 9: The routes

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt`
- Create: `src/main/kotlin/com/finaxis/platform/iam/adapter/inbound/web/AuthorityLimitController.kt`,
  `src/main/kotlin/com/finaxis/platform/iam/adapter/inbound/web/dto/AuthorityLimitApiDtos.kt`
- Create: `src/test/kotlin/com/finaxis/platform/iam/adapter/inbound/web/AuthorityLimitControllerIntegrationTests.kt`

**Interfaces:**
- Consumes: Tasks 6-7's service; `CallerContextResolver.getTenantCaller()`.
- Produces: the routes of the Global Constraints table. DTOs:
  `ProposeAuthorityLimitRequest(@NotNull subjectType, roleId?, userId?, @NotNull operationClass,
  @NotNull @Pattern("^[A-Z]{3}$") currencyCode, @NotNull @Pattern(AMOUNT) maxAmount: String?,
  @NotNull @JsonFormat("dd-MM-yyyy") effectiveFrom, effectiveTo?)`,
  `AuthorityLimitReasonRequest(reason: String?)` (the service owns "required"),
  `AuthorityLimitResponse` (every column of `AuthorityLimit` except `organisationId`,
  `max_amount` as `toPlainString()`), `ApiPage` for the list. Error `@ApiResponse`s only where the
  route adds a reason (`ControllerErrorResponseRuleTests`).

- [ ] **Step 1: Write the failing tests** (MockMvc with a JWT for the active tenant, as
  `BusinessCalendarControllerIntegrationTests` does; prefix `AL-API`):

```kotlin
@Test fun `propose, approve and read a limit over the API`()       // 201, 200, list page
@Test fun `the proposer approving their own limit is a 403 and audited DENIED`()
@Test fun `a body amount with seven decimals is refused`()          // 400 validation_failed
@Test fun `a caller without the view gets 403 on the list`()
@Test fun `a manual journal approval over the limit is 403 and succeeds on retry once raised`()
// a role limit below the journal; POST manual-journals/{id}/approve with Idempotency-Key K ->
// 403 authority_limit_exceeded; then a USER limit above it for the checker, starting today
// (AuthorityLimitRows, decision C: it replaces the role limit); the same K -> 200, journal posted
```

  Plus `ReadGateRules`/`PermissionFreeReadRuleTests`, `RequestBodyValidationArchitectureTest` and
  `ControllerErrorResponseRuleTests` (they must pass unchanged).
- [ ] **Step 2: Run** `./gradlew test --tests '*AuthorityLimitControllerIntegrationTests'`.
  Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the test of Step 2 and `--tests '*PermissionFreeReadRuleTests'
  --tests '*RequestBodyValidationArchitectureTest' --tests '*ControllerErrorResponseRuleTests'
  --tests '*ApiVersioning*'`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(iam): authority limit routes (#508)`.

---

### Task 10: Documentation

**Files:**
- Modify: `CLAUDE.md`, `docs/database/regulatory-erd.md`,
  `docs/adr/0060-regulatory-packs-and-market-policy.md`, `docs/api/foundation-api.md`,
  `docs/security/authorization-model.md`, `docs/security/accounting-authorization.md`,
  `docs/architecture/audit-logging.md`

**Interfaces:** none (prose).

- [ ] **Step 1: `CLAUDE.md`.** In the E0 paragraph: "#508 built `V63` (the authority limits:
  `authority_limit`, the `AuthorityLimits` port in `common::authority`, and its first adopters,
  manual-journal approval and reversal)" and drop "the authority limits (#508)" from the planned
  list. A `V63__authority_limits.sql` bullet after `V62`'s, in its style: one table and three
  permissions, no trigger; the grant (`SELECT, INSERT`, column `UPDATE` of the eight columns, no
  `DELETE`, `NarrowedTablePrivileges`); the codes, ids, kinds, risks and grants (administrators
  only, not `ACCOUNTING_APPROVER`); "The catalogue is now 110 codes, 109 `ACTIVE`, and the E0 block
  is `…001`-`…013`"; Q11's rule (user replaces role; highest role at the act's scope; functional
  currency; `NONE_CONFIGURED` proceeds); the refusal code and its `operationClass` fact. The summary
  line "`V63` is the authority limits (one table, three permissions)." In "Authorization", one
  bullet: **amount authority is a port** (`AuthorityLimits.check` in `common::authority`, iam's
  implementation; a new guarded act calls it inside its own transaction through
  `AuthorityLimitGuard` or its module's equivalent, refuses `OVER` with a `DENIED` row naming the
  class and never the amount, and a new class is an enum value plus its adopter).
- [ ] **Step 2: ERD.** "As built (#508)" under the #508 section, decisions A-R one line each; the
  migration table row `V63 (built)`; the permissions rows `(built, V63)`; the cross-link row
  "built". Note O1-O6 under "Open items", one line each, from the section "Open questions for the
  owner" at the end of `docs/superpowers/plans/2026-12-18-e0-508-authority-limits.md` (it is not
  in this brief; read it there).
- [ ] **Step 3: ADR 0060.** Status paragraph: "#508 built `V63`, the authority limits (D10, W5,
  Q11, Q12) …". Do not change any decision text.
- [ ] **Step 4: The others.** `foundation-api.md`: the six routes. `authorization-model.md`: the
  three codes, the self rule. `accounting-authorization.md`: the two adopters and the refusal.
  `audit-logging.md`: the `operationClass` key in the accounting allow-list table and the four
  `authority_limit.*` actions with their metadata.
- [ ] **Step 5: Check** lines at most 100 in every touched Markdown file (`awk 'length > 100'`).
- [ ] **Step 6: Commit** `docs: authority limits (#508)`.

---

## Open questions for the owner (with recommendations)

- **O1. "Stricter of several roles" (issue) against Q11's "highest" (ADR).** Built: highest
  (Q11, accepted). Options: a. keep Q11 and amend the issue's acceptance box (recommended:
  permissions are additive, so a second role that lowers authority would surprise); b. lowest role
  limit (Q11's option B): a one-function change in `AuthorityLimitRule` and its tests, plus an ADR
  amendment. **This blocks ticking the issue's box as written.**
- **O2. An actor with no applicable limit in a tenant that limits others.** Built: proceeds
  (`NONE_CONFIGURED`, W5/D10 literal). Options: a. keep (recommended for v1: opt-in role by role,
  no lock-out of administrators); b. fail closed for a class once any limit for it is in force;
  c. fail closed when the tenant's pack sets `authority_limits_required = true` (recommended as the
  follow-up once #510/#512 land: the pack, not this code, decides).
- **O3. Ending a limit with no successor.** The ERD has no status for it. Options: a. a follow-up
  migration adding an end request (`ENDED`, maker-checker) with an ADR amendment (recommended);
  b. only bounded windows (`effective_to` at proposal) and successors.
- **O4. Manual-journal amount.** Built: the draft's declared debit functional total. Option: the
  posted journal's `total_debit_functional`, checked after the engine (the realised line of a
  settlement at carrying value counts). Recommended: keep (no posting work is done or rolled back
  for a refusal; the checker reviews the declared figures).
- **O5. Roles that do not grant the act's permission.** Built: every role held at scope counts
  (Q11's text). Option: count only roles that grant `journal.approve` / `journal.reverse`.
  Recommended: keep for v1, revisit when E4 adds classes whose permissions differ by role.
- **O6. Product reversals.** `PostingService.reverseInTransaction` reaches the same service, so a
  product's reversal is checked as `JOURNAL_REVERSE`. Recommended: keep; E4/E6 may add their own
  classes and the reversal can take the product's class then.

## Assumptions

- `btree_gist`'s `gist_text_ops` and `gist_bpchar_ops` exist in schema `extensions` (ADR 0060's
  listed assumption; Task 1 proves or stops).
- `organisation.base_currency_code` is the functional currency (`FunctionalCurrencyLock`'s
  reading) and does not change while limits exist.
- `IdempotencyExecutor` commits an idempotency record only with a successful mutation (its KDoc:
  "executes one successful mutation"); Task 9 proves the retry.
