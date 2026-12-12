# Accounting REST API (#52): design and delivery plan

Status: **owner decisions recorded (section 6), nothing implemented.** Baseline `main` = `4e16d1b`.
Epic #55 lists #52 under **Phase F** (delivery); every Phase E dependency (#47, #49, #50, #51) is closed.

## 1. Verified starting point

| Fact | Evidence |
| --- | --- |
| No accounting controller exists; only `PostingIdempotencyTransactionBoundary` (SERIALIZABLE, `modulePackage = accounting`) | `accounting/adapter/inbound/idempotency/` |
| Every POST/PUT/PATCH/DELETE must carry `@IdempotentMutation`; every accounting one must be `SERIALIZABLE` (build + startup) | `ApiVersioningArchitectureTest`, `AccountingIdempotentMutationRuleTests`, `IdempotentMutationDeclarationCheck` |
| Inside that boundary a route may call only joining entries; self-opening `ManualJournalService.approve` / `PostingTransactionBoundary.execute` `check(...)`-fail (a 500) | `PostingTransactionBoundary.kt:140`, `ManualJournalService.kt:278` |
| Accounting may not depend on `lifecycle`/`iam`, so `CallerContextResolver`/`TenantCaller` are unreachable; the caller comes from `AccountingContextLookup.require()` | `AccountingBoundaryRuleTests`, `AccountingCallerContextRuleTests` |
| `AccountingContextLookup` is an interface, so a web adapter depending on it breaks `ReadGateRules.WEB_DEPENDENCY_ALLOWLIST` | `ReadGateRules.kt:72,232` |
| Accounting's `allowedDependencies` lack `common::web-api` (`ApiPage`, `ApiProblem`) and `common::web-versioning` (`ApiPaths`) | `accounting/package-info.java` |
| Foundation `ApiPage` is offset-based; the accounting contract bans `OFFSET` and leaves the keyset web envelope to #52 | `accounting-foundation.md:1022-1113`, `PaginationArchitectureTest` |
| `ApiJsonCodec` writes `BigDecimal` as a JSON number; no money DTO exists | `ApiJsonCodec.kt` |
| `dd-MM-yyyy` is applied to JSON bodies only; no `@RequestParam LocalDate` exists anywhere | `ApiDateFormats.kt`, survey |
| Domain `require`/`check` (e.g. `AccountCode`) reach `ApiExceptionHandler` as 500 `internal_error` | `GlAccountModel.kt:99`, `ApiExceptionHandler.kt:264` |
| Reads a GET would call **without** `@GatedRead`: `ChartOfAccountsService.get/list/ancestry`, `FiscalPeriodLifecycleService.get`, `ManualJournalService.get`, `PostingRuleService.getVersion/getLegs`, `PostingLineageService.*`, `ControlAccountReconciliationService.listRuns` | grep of `@GatedRead` |
| Already gated: `FiscalCalendarQueryService.*`, `FiscalPeriodCloseRequestService.list`, `ManualJournalService.revisions`, `LedgerReportingService.*`, `FinancialStatementService.*`, `DailyBalanceRebuildHistoryService.list` | same |
| No list/search service: journals, manual journals, posting rules (port `findVersions` exists), control accounts | ports grep |
| Existing indexes cover the new lists with **zero migrations**: `idx_journal_entry_posting_date (org, posting_date, id)`, `idx_manual_journal_organisation_status`, `idx_posting_rule_event`, `uq_gl_account_control_kind` | `V7`, `V10`, `V8`, `V11` |
| No accounting service calls `requireBranchPermission`. The tenant check counts only tenant-scope assignments, so `BRANCH_MANAGER`'s branch-scoped `accounting_report.view` is **refused today** (it fails safely but has no effect) | `AuthorizationService.listEffectivePermissions` (`effectivePermissions(membership, null)`) |
| `requireBranchPermission` goes through branch visibility (a tenant grant, or a grant on an ACTIVE branch); its KDoc ("nothing validates…", "no issue tracks this") is stale | `AuthorizationService.kt:310,375` |
| `accounting_report.export` is the only `KNOWINGLY_UNENFORCED` code | `AccountingPermissionEnforcementCoverageTests:271` |
| `SubledgerStatementScope` has no `actorId` (the ledger cursor's does) | `SubledgerStatements.kt:38`, `LedgerPageCursors.kt:25` |
| No `SubledgerStatementProvider` is implemented by any product module yet | grep |

## 2. Design decisions (proposed; owner to confirm, see section 6)

**D1 Caller.** Each accounting controller injects `AccountingContextLookup` and builds commands only from
`require()` (`actorId`, `organisationId`, `branchId`). Add it to `WEB_DEPENDENCY_ALLOWLIST`, with a reason:
it is the accounting equivalent of `CallerContextResolver`, which cannot cross the module boundary.
A request whose active organisation is `PLATFORM` is refused with 422 `accounting.platform_context_not_supported`.

**D2 Module wiring.** Add `common::web-api` and `common::web-versioning` to accounting's `allowedDependencies`.
Add `ApiPaths.ACCOUNTING = "/api/v1/accounting"`. Extend `HexagonalArchitectureTest`'s web allow-list only if it fails,
and record the reason in the PR. The `BIAN:` line is unchanged.

**D3 Transactions.** Every accounting mutation is `@IdempotentMutation(scope = TENANT, transaction = SERIALIZABLE)`.
Each route calls `PostingService.post`/`reverseInTransaction`, `ManualJournalService.approveInTransaction`,
`ControlAccountReconciliationService.run`, or a plain `@Transactional` (REQUIRED) service, which joins. An ArchUnit rule
forbids accounting web adapters from calling `ManualJournalService.approve`, `PostingService.reverse` or
`PostingTransactionBoundary`.

**D4 Read-only POSTs** (posting-rule dry-run and preview) also take `@IdempotentMutation(SERIALIZABLE)`. The versioning
rule demands it, the services join the transaction harmlessly, and a replay returns the stored answer. This avoids
weakening a platform rule for two low-volume config routes.

**D5 Money on the wire.** `{"amount": "1000.00", "currency_code": "KES"}`:
- `amount` is `BigDecimal.toPlainString()` of the value the read model returns. It is never rescaled or rounded and
  never in exponent form.
- The input DTO takes a string matching `^-?\d{1,17}(\.\d{1,6})?$`, which fits `NUMERIC(23,6)`.
- One `MoneyDto` in `accounting.adapter.inbound.web.dto`, plus a contract test on both the JSON and the OpenAPI schema
  (`type: string`). Adding currencies later (#122) is additive.

**D6 Keyset envelope.** Add `ApiKeysetPage<T>{items, next_cursor, page_size}` in `common.web.api`, with
`PaginationArchitectureTest` taught to accept it. It needs `cursor` and `size` parameters instead of `page`/`size`.
- Ledger pages use `LedgerPageCursors` (sealed, bound to the actor).
- New lists use an opaque sealed cursor from the same `LedgerPageCursors.sealFields` with their own purpose label.
- No list accepts a raw keyset tuple or running balance, so reconciliation `listRuns`' raw `UUID` cursor is sealed at
  the adapter.
- Small configuration lists (fiscal years, periods) stay on the existing bounded `FiscalCalendarPage`. These map to
  `ApiPage` only where the service already counts.

**D7 Date query parameters.** `dd-MM-yyyy`, STRICT, the same as the JSON bodies:
- First try the property `spring.mvc.format.date=dd-MM-yyyy` (properties first).
- A test proves `31-02-2026` is refused with 400 `invalid_parameter`.
- If the property cannot be strict, add a `Converter` with KDoc naming the property and why it does not fit, and an
  inventory entry in `configuration-properties.md`.

**D8 Errors.**
- Request DTOs carry Bean Validation that mirrors every domain `require` (for example the `AccountCode` pattern).
- Adapter mapping wraps the remaining value-object construction and turns `IllegalArgumentException` into
  `InvalidRequestException("invalid_parameter")`.
- A contract test drives each route with malformed input and asserts no 500.
- Codes stay the existing `accounting.*` constants. A route adds no code without adding it to `PostingErrorCodes` and
  the API doc table.

**D9 Branch authorisation (owner default: confirm).**
- **Writes** are tenant-wide and unchanged.
- **Reads** of reports (trial balance, ledger, rollup, balance sheet, income statement) and journals (search, detail,
  lineage) are branch-aware:
  - With a `branch_id`, the service calls `requireBranchPermission(..., branchId, code)` **before** `branchBelongsTo`.
    A branch-scoped caller with an unknown branch gets 403, and a tenant-wide caller with an unknown branch gets the
    existing `accounting.branch_not_in_organisation`.
  - Without a `branch_id`, it calls the tenant check.
  - Journal detail checks the journal's own branch, or the tenant check for a branchless journal. A branch-scoped
    caller gets 403 for both an unknown id and a foreign journal (ADR 0030 point 5).
- This makes `BRANCH_MANAGER`'s seeded `accounting_report.view` effective for its own branch, so no migration is needed.
  Configuration reads (chart, calendar, rules, reconciliation) stay tenant-wide.
- Fix the stale KDoc on `AccountingPermissionGuard.requireBranchPermission`.

**D10 No tolerance and no identity in any request DTO.** An ArchUnit rule over `accounting.adapter.inbound.web.dto`
refuses fields named `tolerance*`, `actor*`, `organisation*`, `requested_by` and `decided_by`.

**D11 Out of scope for v1:**
- the daily-balance rebuild endpoint;
- any arbitrary posting-package endpoint (`PostingService.post` gets no route);
- unrestricted exports;
- a sub-ledger statement route, since no provider exists yet. The actor binding of the statement token still ships now:
  a small change plus a test, so the follow-up from #403 closes.

**D12 Rate limits.**
- Reports and journal search get a new `accounting-report` policy (proposed 60/min per tenant), ordered before
  `GET /api/v1/**`.
- The export route (if any, Q4) uses the existing `tenant-export`.
- The closed enum and `application.yaml` change together.

## 3. Route map (`/api/v1/accounting`)

Legend: G = needs `@GatedRead` added to an existing method; N = new gated list service. Unmarked reads are already gated.

| Area | Routes |
| --- | --- |
| Chart | `GET /gl-accounts` (G, keyset by code) · `GET /gl-accounts/{id}` (G) · `GET /gl-accounts/{id}/ancestry` (G) · `POST /gl-accounts` · `PATCH /gl-accounts/{id}` · `POST /gl-accounts/{id}/{submit\|approve\|reject\|deactivate\|cancel}` |
| Calendar | `GET /fiscal-years` · `GET /fiscal-years/{id}` · `POST /fiscal-years` (layout, `materialiseYear`) · `POST /fiscal-years/undivided` (`createYear`) · `POST /fiscal-years/{id}/periods` · `GET /fiscal-periods` · `GET /fiscal-periods/{id}` (G) · `GET /fiscal-periods/{id}/close-evidence` · `POST /fiscal-periods/{id}/{open\|close\|reopen\|lock}` |
| Close requests | `POST /fiscal-periods/{id}/close-requests` · `GET /fiscal-periods/{id}/close-requests` · `POST /fiscal-period-close-requests/{id}/{approve\|reject\|withdraw}` |
| Posting rules | `GET /posting-rules` (N) · `POST /posting-rules` · `GET /posting-rules/{id}/versions` (N over `findVersions`) · `POST /posting-rules/{id}/versions` · `GET /posting-rule-versions/{id}` (G, legs inline) · `PATCH /posting-rule-versions/{id}` · `POST /posting-rule-versions/{id}/{submit\|approve\|reject\|cancel\|retire\|preview}` · `POST /posting-rules/dry-run` |
| Manual journals | `GET /manual-journals` (N: status and date filters, keyset) · `GET /manual-journals/{id}` (G) · `GET /manual-journals/{id}/revisions` · `POST /manual-journals` · `PATCH /manual-journals/{id}` · `POST /manual-journals/{id}/{submit\|approve\|reject\|cancel\|cancel-stranded}` |
| Journals | `GET /journals` (N: `from`/`to` required, at most 366 days, optional `branch_id`/`fiscal_period_id`, keyset on `idx_journal_entry_posting_date`) · `GET /journals/{id}` · `GET /journals/by-number/{entry_number}` · `GET /journals/{id}/lineage` (G) · `POST /journals/{id}/reversal` |
| Reconciliation | `GET /control-accounts` (N, or a `control=true` filter on `gl-accounts`, see Q6) · `POST /control-accounts/{id}/reconciliation-runs` · `GET /control-accounts/{id}/reconciliation-runs` (G) · `POST /reconciliation-runs/{id}/resolve` · `GET /daily-balance-rebuilds` (history only) |
| Reports | `GET /reports/trial-balance` · `GET /reports/gl-accounts/{id}/ledger` (sealed cursor) · `GET /reports/account-rollup` · `GET /reports/balance-sheet` · `GET /reports/income-statement` · optional `GET /reports/trial-balance/export` (Q4) |

The financial-statement docs state the #370 limit: until year-end close exists, "current earnings" means profit
since inception.

## 4. Delivery stack (one conventional commit per PR, each green on its own base)

| # | PR | Contents | Tests (unit + Testcontainers) |
| --- | --- | --- | --- |
| 0 | `docs(adr)` | ADR 0051 recording D1-D12 and the owner answers; amend `foundation-api.md` structure | none (doc only) |
| 1 | `feat(accounting): chart of accounts API` | D1, D2, D5 (`MoneyDto` unused yet, so it may slip to PR 5), D6 envelope, D7, D8 scaffolding, `@GatedRead` on the chart reads, all chart routes, ADR 0030 read-back | permission (named 403), cross-tenant 404, idempotent replay, no-500 sweep, OpenAPI naming and contract, D10 rule |
| 2 | `feat(accounting): fiscal calendar and period-close API` | calendar, periods, close requests | maker-checker and break-glass refusals over HTTP, `require_maker_checker_for_period_close` |
| 3 | `feat(accounting): posting-rule API` | new rule and version list services, dry-run and preview (D4) | dry-run STRICT vs REPORT_PROBLEM, replay |
| 4 | `feat(accounting): manual-journal API` | new list service, `approveInTransaction` route, revisions | atomicity probe via HTTP approve, SERIALIZABLE retry 409 code, self-approval `DENIED` |
| 5 | `feat(accounting): journal search, detail and reversal API` | new search service, D9 on journals, money DTO live | branch isolation (tenant-wide / branch-scoped / suspended branch), reversal replay applies once |
| 6 | `feat(accounting): reconciliation API` | runs (no tolerance field), resolve, control-account list, rebuild history | tolerance-free contract, readiness unaffected |
| 7 | `feat(accounting): report API` | D9 on reports, `BRANCH_MANAGER` effective, `accounting-report` rate-limit policy, statement-token actor binding | branch matrix, cursor stale/invalid/foreign-actor, window caps |
| 8 | `feat(accounting): bounded trial-balance export` (if Q4 = yes) | `accounting_report.export` check, remove allow-list entry, `tenant-export` rule | export permission is separate from view, row cap, rate limit |

Each PR also updates `docs/api/foundation-api.md` (a new "Accounting" endpoint section), `scripts/local-smoke.sh`
(PR 1 and PR 7: one read and one idempotent write), `CLAUDE.md` "Implementation status" (PR 1 and the last one) and
the #52 checklist. **Zero Flyway migrations.**

## 5. Risks

- **Throughput.** Every accounting mutation is SERIALIZABLE, and #419 (cross-tenant conflicts on `reference_sequence`)
  bears on posting routes. The API exposes it but does not fix it, and the 409 retry-exhausted code is documented.
- **The new journal search** is bounded to 366 days on an existing index. A branch filter is a residual predicate,
  acceptable within the window; measure it in PR 5 with `EXPLAIN` in a test, as `AuditQueryPlanTests` does.
- **Read-model and lineage DTOs must not leak `posting_request.request_fingerprint` or raw facts**, so the public DTOs
  are allow-listed field by field.

## 6. Owner decisions (2026-12-12)

- **Q1 Branch rule:** branch-aware reads and tenant-wide writes (D9); `BRANCH_MANAGER`'s grant is made effective.
- **Q3 Money:** the stored value as a plain decimal string, unrounded (D5).
- **Q4 Export:** one bounded trial-balance CSV export ships in #52 (PR 8).
- **Q5 Delivery:** the nine-PR stack in section 4.

Still open; the recommendation applies unless the owner says otherwise:

- **Q2** Refuse the `PLATFORM` organisation (D1).
- **Q6** Control accounts are a `control=true` filter on `GET /gl-accounts`, not a separate route.
- **Q7** The statement-token actor binding ships in PR 7.
