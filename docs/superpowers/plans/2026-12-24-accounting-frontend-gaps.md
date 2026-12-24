# Accounting Frontend Gaps Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** search the chart, name accounts and people on accounting records, and list everything
awaiting an accounting approval.

**Architecture:** read-only additions to the accounting module. Names are read by separate ports,
once for each response, and joined to the existing views in the query services, so the posting
engine's own ports do not change. Approvals are one `UNION ALL` read behind one query service.

**Tech Stack:** Kotlin, Spring Boot 4.2, jOOQ, PostgreSQL (Testcontainers in tests).

**Spec:** `docs/superpowers/specs/2026-12-24-accounting-frontend-gaps-design.md`

## Global Constraints

- No migration and no new permission. If an index proves necessary, stop and tell the owner.
- "A label never holds an amount."
- "They are read in one statement for each journal, never one for each line."
- "One page costs one extra read for each kind of fact, never one for each row."
- `q` "is trimmed and is 1 to 100 characters (otherwise 400 `invalid_parameter`)".
- "A tenant caller gets null for platform staff, as on branches, and null for the system."
- `GET /tenant/approvals/pending-count` is unchanged.
- Three stacked pull requests, one conventional commit each: tasks 1-2, tasks 3-4, tasks 5-6.
- Every read is tenant-filtered, `@GatedRead`, and asks its permission before its first store call.
- `./gradlew staticAnalysis` after every task; `./gradlew qualityGate` once before each push.
- Each task updates `docs/api/foundation-api.md` for the routes it changes.

## Review Focus

- A `q` holding `%`, `_` or `\` matches those characters only (task 1).
- A person with a manual journal posted to several branches is named on every one of the journals,
  not only the primary one (task 4).
- A draft that was returned and submitted again names its latest submitter, and a record that was
  never approved has a null `approved_by` (task 3).
- A person who created a draft that someone else submitted does not see it in their approvals
  (task 5).
- Two records submitted at the same instant never repeat or vanish between pages (task 5).

---

## Pull request 1: `claude/accounting-account-search`

### Task 1: Search the chart

**Files:**
- Modify: `accounting/application/ChartOfAccountsService.kt`,
  `accounting/application/GlAccountPorts.kt`,
  `accounting/adapter/outbound/persistence/JooqGlAccountStore.kt`,
  `accounting/adapter/inbound/web/GlAccountController.kt`, the four test fakes of `GlAccountStore`
- Test: `accounting/ChartOfAccountsIntegrationTests.kt`,
  `adapter/inbound/web/GlAccountControllerTests.kt`

**Interfaces:**
- Produces: `ListGlAccountsCommand.search: String? = null`;
  `GlAccountStore.list(organisationId, afterCode, pageSize, isControlAccount = null, search = null)`

- [ ] **Step 1: Write the failing tests.** In `ChartOfAccountsIntegrationTests`, over accounts
  `1000 Cash at bank`, `1100 Petty cash`, `2000 Savings 5%_fee`, `10A0 Till`, and a cancelled
  `1900 Cash old`:

```kotlin
assertEquals(listOf("1000", "1100"), codes(search = "CASH"))      // any part of a name, any case
assertEquals(listOf("1000", "10A0"), codes(search = " 10 "))      // start of a code, trimmed
assertEquals(listOf("10A0"), codes(search = "10a"))
assertEquals(emptyList(), codes(search = "00"))                   // not the middle of a code
assertEquals(listOf("2000"), codes(search = "5%_"))               // wildcards are characters
assertEquals(emptyList(), codes(search = "c%h"))
assertEquals(listOf("1100"), codes(search = "cash", after = "1000", size = 1))
listOf("", "   ", "x".repeat(101)).forEach { assertInvalidParameter { codes(search = it) } }
```

  In `GlAccountControllerTests`: `?q=cash&control=true` reaches the command as `search = "cash"`.
- [ ] **Step 2:** `./gradlew test --tests '*ChartOfAccountsIntegrationTests' --tests
  '*GlAccountControllerTests'`.
  Expected: does not compile (`search` unknown); add the parameter unused, then the assertions fail.
- [ ] **Step 3: Implement.** The service trims and checks the length after the permission check; the
  store adds `startsWithIgnoreCase(code)` or `containsIgnoreCase(name)`, which escape wildcards.
- [ ] **Step 4:** the same command. Expected: PASS.

### Task 2: Account code and name on journal lines

**Files:**
- Create: `accounting/application/GlAccountNames.kt`,
  `accounting/adapter/outbound/persistence/JooqGlAccountNameLookup.kt`
- Modify: `application/ledger/JournalQueries.kt`, `application/ledger/PostingLineageService.kt`,
  `application/manual/ManualJournalService.kt` (`get`, `revisions`), the two controllers and DTO
  files
- Test: `accounting/JournalApiIntegrationTests.kt`, `accounting/ManualJournalIntegrationTests.kt`,
  `JournalControllerTests.kt`, `ManualJournalControllerTests.kt`

**Interfaces:**
- Produces: `data class GlAccountName(val code: String, val name: String)`;
  `interface GlAccountNameLookup { fun find(organisationId: UUID, accountIds: Collection<UUID>):
  Map<UUID, GlAccountName> }`;
  `accountNames: Map<UUID, GlAccountName>` on `PostedJournal`, `PostingLineage`,
  `ManualJournalDetail` and the revision page; `account_code` and `account_name` (never null) on
  `JournalLineResponse` and `ManualJournalLineResponse`

- [ ] **Step 1: Write the failing tests.** Over the API: detail, by number, lineage and reversal of
  a
  posted journal, and detail and revisions of a draft, each show
  `lines[0].account_code == "1000"` and `account_name == "Cash at bank"`; after a rename the new
  name shows; a reader with `journal.view` and no `gl_account.view` still sees both; a lookup by
  another tenant returns an empty map; a two-line journal costs one lookup call.
- [ ] **Step 2:** run the four classes. Expected: the fields are missing.
- [ ] **Step 3: Implement** the lookup (one `IN` statement; an empty list reads nothing) and pass
  the
  map to the response mappers.
- [ ] **Step 4:** run the four classes and `*RuleTests`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(accounting): search the chart and name accounts on journal lines`,
  with the spec and this plan. Gate, push, draft pull request.

---

## Pull request 2: `claude/accounting-record-actors`

### Task 3: Who made, submitted and approved a GL account or a manual journal

**Files:**
- Create: `accounting/application/RecordActors.kt`,
  `accounting/adapter/outbound/persistence/JooqRecordActorLookup.kt`
- Modify: `ChartOfAccountsService.kt` (`list`, `get`), `ManualJournalQueryService.kt`,
  `ManualJournalService.kt` (`get`), the two controllers and DTO files
- Test: `accounting/RecordActorsIntegrationTests.kt` (new), the two controller tests

**Interfaces:**
- Produces: `data class RecordActors(val createdBy: ActorRef?, val submittedBy: ActorRef?, val
  approvedBy: ActorRef?)`;
  `interface RecordActorLookup { fun ofGlAccounts(organisationId: UUID, ids: Collection<UUID>):
  Map<UUID, RecordActors>;
  fun ofManualJournals(organisationId: UUID, ids: Collection<UUID>): Map<UUID, RecordActors> }`;
  `created_by`, `submitted_by`, `approved_by` (`ActorRefResponse?`) on the four responses

- [ ] **Step 1: Write the failing tests.** A made, B approved: the three fields name them in list
  and
  detail. Submitted by A, returned, submitted again by A: one submitter, `approved_by` null. A maker
  who is not a member of the tenant, and the system actor, are null. Another tenant's ids give an
  empty map. A page of 20 costs the same number of statements as a page of 2.
- [ ] **Step 2:** run them. Expected: the fields are missing.
- [ ] **Step 3: Implement.** One `DISTINCT ON (entity_id, transition_name)` read of the transition
  log, newest first, for `SUBMIT` and `APPROVE`, joined to the record for its creator; then
  `ActorRefLookup.find`; every reference goes through `shownTo(platformCaller = false)`.
- [ ] **Step 4:** run them. Expected: PASS.

### Task 4: Who posted a journal, and who prepared it

**Files:**
- Modify: `RecordActors.kt`, `JooqRecordActorLookup.kt`, `JournalQueries.kt`,
  `JournalController.kt`,
  `dto/JournalApiDtos.kt`
- Test: `RecordActorsIntegrationTests.kt`, `JournalControllerTests.kt`

**Interfaces:**
- Produces: `data class JournalActors(val postedBy: ActorRef?, val preparedBy: ActorRef?, val
  submittedBy: ActorRef?)`;
  `RecordActorLookup.ofJournals(organisationId: UUID, ids: Collection<UUID>): Map<UUID,
  JournalActors>`;
  `posted_by`, `prepared_by`, `submitted_by` on `JournalSummaryResponse` and `JournalResponse`

- [ ] **Step 1: Write the failing tests.** A journal from an approved manual journal names its
  poster,
  preparer and submitter in search and detail. A manual journal posted to two branches names them on
  both journals. A journal from a posting rule, and the reversal of a manual journal, have a null
  `prepared_by` and `submitted_by`.
- [ ] **Step 2:** run them. Expected: the fields are missing.
- [ ] **Step 3: Implement.** `manual_journal.journal_entry_id` names the primary journal only, so a
  journal reaches its manual journal through the shared `posting_request_id`.
- [ ] **Step 4:** run them and `AccountingQueryPlanTests`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(accounting): show who prepared, submitted, approved and posted a
  record`.
  Gate, push, draft pull request on top of the first.

---

## Pull request 3: `claude/accounting-approvals`

### Task 5: The pending approvals and their counts

**Files:**
- Create: `accounting/application/query/AccountingApprovalQueryService.kt` (with its port and
  models),
  `accounting/adapter/outbound/persistence/JooqPendingAccountingApprovalStore.kt`
- Test: `accounting/AccountingApprovalQueryServiceTests.kt`,
  `accounting/PendingAccountingApprovalIntegrationTests.kt`

**Interfaces:**
- Produces: `enum class AccountingApprovalType(val permission: String)` with the spec table's eleven
  names and permissions; `data class PendingAccountingApproval(type, recordId, label, submittedBy:
  ActorRef?, submittedAt: Instant, branchId: UUID?)`;
  `AccountingApprovalQueryService.list(organisationId: UUID, actorId: UUID, type:
  AccountingApprovalType?, page: Int, size: Int)` and `pendingCounts(organisationId: UUID, actorId:
  UUID): Map<AccountingApprovalType, Long>`

- [ ] **Step 1: Write the failing tests.** Service, with a fake guard: a type not held is never
  passed
  to the store; none held is a 403 naming `gl_account.approve`; asking for a `type` not held is a
  403 naming its permission. Store, one row of each type: the label is exactly the spec table's; the
  row is absent once decided, for its maker, for its last submitter, and for another tenant; the
  order is `submitted_at`, then `type`, then `record_id`; with equal instants, pages of 1 return
  every row once; the counts of each type equal the list's total for that type.
- [ ] **Step 2:** run them. Expected: does not compile, then fails.
- [ ] **Step 3: Implement.** One select for each type, all with the same columns and the shared rule
  "pending, and neither made nor last submitted by the caller"; the list pages their `UNION ALL`,
  and the counts group the same union by type. Records of the first, second and fourth types take
  the submitter from their transition log, the rest from their own columns.
- [ ] **Step 4:** run them. Expected: PASS.

### Task 6: The two routes

**Files:**
- Create: `accounting/adapter/inbound/web/AccountingApprovalController.kt`,
  `adapter/inbound/web/dto/AccountingApprovalApiDtos.kt`
- Modify: `common/web/versioning/ApiPaths.kt`, `docs/adr/0038-*.md`,
  `segregation/SegregationRegistry.kt` (test), `CLAUDE.md`
- Test: `adapter/inbound/web/AccountingApprovalControllerTests.kt`

**Interfaces:**
- Consumes: task 5's service
- Produces: `GET /api/v1/accounting/approvals?page&size&type` (`ApiPage`) and
  `GET /api/v1/accounting/approvals/pending-count` (`{ "total", "by_type" }`)

- [ ] **Step 1: Write the failing tests.** The exact JSON of the spec's two examples; an unknown
  `type` or a `size` over the maximum is a 400; `by_type` holds `0` for a type held with nothing
  waiting and omits a type not held; the segregation suite covers both routes.
- [ ] **Step 2:** run them. Expected: 404.
- [ ] **Step 3: Implement** the controller with no `@PreAuthorize` (the caller may hold any one of
  eleven permissions, so the service decides), and amend ADR 0038 as the spec says.
- [ ] **Step 4:** run them, `*RuleTests` and `*Segregation*`. Expected: PASS.
- [ ] **Step 5: Commit** `feat(accounting): list everything awaiting an accounting approval`. Gate,
  push, draft pull request on top of the second.
