# ADR 0051: The Accounting REST API Surface For Issue #52

## Status

Accepted as the design for #52, under epic #55. This ADR records decisions only: no route,
migration or code lands with it. The implementation is the nine-PR stack in "Owner decisions",
starting with PR 0, which is this document. The owner confirmed Q2, Q6 and Q7 when #52 closed.

Date: 2026-12-12

Builds on:

- [ADR 0025](0025-serializable-posting-and-the-covering-period-lock.md), serializable posting and
  the covering-period lock;
- [ADR 0030](0030-mutation-permission-implies-view-permission.md), a mutation permission implies
  its view permission;
- [ADR 0046](0046-reconciliation-tolerance-is-policy-and-the-proofs-are-scheduled.md), the
  reconciliation tolerance is policy;
- [ADR 0048](0048-period-close-request-and-approval.md), the period close request and its approval.

The design this ADR decides is `docs/superpowers/specs/2026-12-12-accounting-rest-api-design.md`.
Where this ADR and that document differ, this ADR governs (decisions 1 and 6 correct the spec).

## Context

The accounting module has no REST controller. Its only inbound transaction boundary is
`PostingIdempotencyTransactionBoundary`, which is SERIALIZABLE for `modulePackage = accounting`.
A route that calls a service opening its own transaction inside that boundary fails with a 500.
Several constraints shape every route, and the build already enforces most of them:

- Every POST, PUT, PATCH and DELETE carries `@IdempotentMutation`, and every accounting one is
  SERIALIZABLE (`ApiVersioningArchitectureTest`, `AccountingIdempotentMutationRuleTests`,
  `IdempotentMutationDeclarationCheck`).
- Accounting may not depend on `lifecycle` or `iam`, so the caller cannot come from
  `CallerContextResolver`. It comes from `AccountingContextLookup`, which is not on the web
  allow-list.
- The foundation `ApiPage` is offset-based, and the accounting contract forbids `OFFSET`.
- `ApiJsonCodec` writes `BigDecimal` as a JSON number, and no money type exists.
- `dd-MM-yyyy` applies to JSON bodies only. No `@RequestParam LocalDate` exists anywhere.
- Domain `require` and `check` failures reach `ApiExceptionHandler` as 500 `internal_error`.
- Several reads that a GET would call are not marked `@GatedRead`, so a route cannot use them
  until they are.
- Journals, manual journals, posting rules and control accounts have no list or search service.
  Existing indexes already cover the new lists (`idx_journal_entry_posting_date`,
  `idx_manual_journal_organisation_status`, `idx_posting_rule_event`,
  `uq_gl_account_control_kind`), so the surface needs no migration (until #438's V49).
- No accounting service checked a branch when this ADR was written (since changed: the journal
  and report reads, decision 9). The tenant check counts only tenant-scope assignments,
  so `BRANCH_MANAGER`'s branch-scoped `accounting_report.view` was refused. That fails
  safely, but the grant has no effect.
- `accounting_report.export` is the only code marked `KNOWINGLY_UNENFORCED`.
- `SubledgerStatementScope` has no actor, although the ledger cursor has one, and no
  `SubledgerStatementProvider` is implemented by any product module yet.

## Decision

Each item below records one decision from the design (its reference is in brackets). Items 1 and
6 change the spec.

1. **Caller (D1).** Each accounting controller injects `AccountingContextLookup` and builds
   commands only from its `require()` result: the actor, the organisation and the branch. The
   interface joins `ReadGateRules.WEB_DEPENDENCY_ALLOWLIST`, because it is the accounting
   counterpart of `CallerContextResolver`, which cannot cross the module boundary. A request whose
   active organisation is the reserved `PLATFORM` organisation is refused with the platform's
   existing `WrongContext.tenantNotPlatform()` (403, `tenant_context_required`). That is the answer
   every other tenant route gives, so no new accounting code is needed.

2. **Module wiring (D2).** Accounting's `allowedDependencies` gain `common::web-api` (for
   `ApiPage` and `ApiProblem`) and `common::web-versioning` (for `ApiPaths`).
   `ApiPaths.ACCOUNTING` is `/api/v1/accounting`. `HexagonalArchitectureTest`'s web allow-list is
   widened only if it fails, and the reason goes in that PR. The `BIAN:` line is unchanged.

3. **Transactions (D3).** Every accounting mutation is
   `@IdempotentMutation(scope = TENANT, transaction = SERIALIZABLE)`, as ADR 0025 requires. A route
   calls one of the joining entries: `PostingService.post` or `reverseInTransaction`,
   `ManualJournalService.approveInTransaction`, `ControlAccountReconciliationService.run`, or a
   `@Transactional` service that joins the caller's transaction. An ArchUnit rule forbids
   accounting web adapters from calling `ManualJournalService.approve`, `PostingService.reverse`
   or `PostingTransactionBoundary`, which open their own transaction.

4. **Read-only POSTs (D4).** The posting-rule dry-run and preview routes also take
   `@IdempotentMutation(SERIALIZABLE)`. The versioning rule demands it, the services join the
   transaction harmlessly, and a replay returns the stored answer. This avoids weakening a platform
   rule for two low-volume configuration routes.

5. **Money on the wire (D5).** An amount is a JSON string beside its currency, for example
   `{"amount": "1000.00", "currency_code": "KES"}`.
   - The output is `BigDecimal.toPlainString()` of the value the read model returns. It is never
     rescaled, rounded or written in exponent form.
   - The input must match `^-?\d{1,17}(\.\d{1,6})?$`, which fits `NUMERIC(23,6)`.
   - **Shape, decided in the journals change:** the DTOs keep **flat per-line fields**, not a
     `MoneyDto`. A journal line carries two amounts in two currencies (`amount` with
     `currency_code`, `functional_amount` with `functional_currency_code`) and a rate, so a nested
     money object would repeat the currency or hide which currency a header total is in. Each
     amount is a flat string property typed `string` in OpenAPI. A contract test checks both the
     JSON and the OpenAPI schema (`type: string`). Currencies added later (#122) are additive.

6. **Keyset envelope (D6, corrected).** `ApiKeysetPage<T>` (`items`, `next_cursor`, `page_size`)
   lives in `common.web.api`. `PaginationArchitectureTest` accepts it, and a keyset list takes
   `cursor` and `size` where an offset list takes `page` and `size`.
   - The chart of accounts pages by account code, and its `next_cursor` is the last code itself.
     A code is a public, tenant-scoped identifier and carries no state, so it needs no seal. The
     spec's proposal of a sealed cursor for every new list is narrowed by this item.
   - A list whose keyset carries state, or an ordering a client must not forge, uses the sealed
     `LedgerPageCursors` form with its own purpose label. Ledger pages already use it.
   - No other list accepts a raw keyset tuple or a running balance. (Reconciliation `listRuns`'
     uuid cursor was to be sealed at the adapter; see the amendment below, it is not.)
   - Small configuration lists (fiscal years, periods) stay on the bounded `FiscalCalendarPage`.
   - **A public, non-secret identifier cursor needs no seal**: an account code, a rule code, a
     version number or a uuidv7 id (the manual-journal list's) carries nothing a caller may not
     see, and every query is tenant-filtered. Only a cursor that carries state or a private
     tuple is sealed.
   - **Amendment, journal search:** the journal search's `(posting_date, id)` pair is a public,
     non-secret keyset tuple and needs no seal. The posting date and the uuidv7 id are facts the
     caller can already read on the journals it may see. Every statement is tenant-filtered and
     bounded by the request's own `from`/`to` window, so a cursor naming another tenant's journal
     or a date outside the window only moves where the walk starts inside the caller's own window.
     It is a position, never a filter that widens the result. A cursor is formatted
     `<yyyy-MM-dd>.<uuid>` and parsed strictly; anything else is 400 `invalid_parameter`.
   - **Amendment, reconciliation runs:** the runs listing's cursor is the last run id, a public
    uuidv7 under the rule above, so it is unsealed and parsed strictly (a non-canonical uuid is
    400 `invalid_parameter`). The listing is `@GatedRead`. An account the tenant does not have is
    404 `accounting.gl_account_not_found` on both the run and the listing, and an account that is
    not a control account is 422 `accounting.not_a_control_account` on both, rather than an empty
    page.
  - **Amendment, rebuild history:** `GET /daily-balance-rebuilds` answers 200 with an empty page
    for an `account_id` the tenant does not have, unlike the runs listing. It is evidence history
    over the existing gated `DailyBalanceRebuildHistoryService`, which reads rows by key and
    holds no account lookup of its own; an account with no evidence and one that does not exist
    read the same, and no other tenant's rows are ever returned.
  - **Amendment, reconciliation transaction and body:** the run route calls
    `ControlAccountReconciliationService.run` directly: its `REPEATABLE_READ` joins the
    boundary's `SERIALIZABLE` transaction, which `PostgresProofSnapshot` accepts as the stronger
    level, so no joining entry was added. The snapshot is fixed at the executor's first statement
    and both sides read that same snapshot, so an importing provider may use `REPEATABLE_READ` or
    `SERIALIZABLE`; an exhausted retry reports `accounting.posting_retries_exhausted` even though
    the route posts nothing. The run body carries only `as_of_date` and an optional `branch_id`;
    the tolerance is output only.
  - **Per-aggregate histories are exempt from the keyset rule** and stay offset `ApiPage`s on
     `HistoryPage`: a period's close requests, a draft's revisions and an account's rebuild
     evidence. Each is bounded by the one aggregate it belongs to (`HistoryPage`'s KDoc), not by
     the tenant's volume, so `OFFSET` never has far to skip.
   - **Deviation, manual-journal date filter:** the list originally filtered by `status` only,
     because a draft's business dates are nullable and unindexed and no migration was allowed in
     that change. It was delivered by #438 with `V49`'s partial index on `posting_date`: `from`
     and `to` filter on `posting_date` (inclusive), and a draft with no posting date is excluded
     when a range is given.

   - **Amendment, report API (PR 7):** the account ledger's `next_cursor` is the service's own
     sealed token (`LedgerPageCursors`, bound to the actor, account, branch and window), passed
     through the adapter untouched; the running balance travels only inside it. A forged,
     expired or foreign cursor is 422 `accounting.report_cursor_invalid`, a walk the ledger
     outran 422 `accounting.report_cursor_stale`. The ledger page is its own envelope
     (`opening_signed`, `movements`, `closing_signed`, `next_cursor`) rather than
     `ApiKeysetPage`, since the page carries the balances, and it declares `cursor` and `size`.
     The balance-sheet and the roll-up are single report documents sized by the tenant's chart
     (itself listed by a paginated route), returned whole in an object, not a raw collection. The
     balance sheet's date parameter is `as_of`; a trial balance, roll-up or income statement
     takes `fiscal_period_id` or `from` and `to`, as the services' queries do. Report amounts
     are plain decimal strings (`toPlainString()`), `*_signed` ones debit positive. Docs state
     the #370 limit: until a year-end close exists, current earnings is profit since inception.

7. **Date query parameters (D7).** Query dates use `dd-MM-yyyy`, strictly, as the JSON bodies do.
   - **Decided in the journals change:** a bean-free, controller-local strict parse. A date query
     parameter is a `String`, parsed by `parseQueryDate` (in `AccountingCaller.kt`, shared by the
     accounting controllers) with `ApiDateFormats.DATE` (`dd-MM-uuuu`, `ResolverStyle.STRICT`),
     and a failure is 400 `invalid_parameter`. There is no `Converter`, no `@Bean` and no property,
     so `docs/development/configuration-properties.md` has no entry to add.
   - **Why not the property:** `spring.mvc.format.date` is parsed with the `SMART` resolver style, which
     clamps `31-02-2026` to a real day instead of refusing it. **Why not
     `@DateTimeFormat(pattern = "dd-MM-yyyy")`:** the journals change tried it, and the integration
     test showed `from=2027-01-01` answered 200, because Spring's pattern formatter accepts an ISO
     date as well, so the public format would not be the only one.
   - The OpenAPI parameter is `type: string` with the pattern `^\d{2}-\d{2}-\d{4}$`.

8. **Errors (D8).** Request DTOs carry Bean Validation that mirrors every domain `require`, for
   example the `AccountCode` pattern. Adapter mapping turns an `IllegalArgumentException` from
   value-object construction into `InvalidRequestException("invalid_parameter")`. A contract test
   drives each route with malformed input and asserts that none returns a 500. Codes stay the
   existing `accounting.*` constants. A route adds no code unless the code is also added to
   `PostingErrorCodes` and to the API document's table.

9. **Branch authorisation (D9, owner decision Q1).** Writes are tenant-wide and unchanged. Reads of
   reports (trial balance, ledger, rollup, balance sheet, income statement) and journals (search,
   detail, lineage) are branch-aware.
   - With a `branch_id`, the service calls `requireBranchPermission` before `branchBelongsTo`. A
     branch-scoped caller with an unknown branch gets 403. A tenant-wide caller gets the existing
     `accounting.branch_not_in_organisation`.
   - Without a `branch_id`, the tenant check applies.
   - Journal detail, by-number and lineage are decided **from the grants before any store read**:
     `AccountingPermissionGuard.branchVisibility` answers `TenantWide` or the set of `ACTIVE`
     branches granting `journal.view`. An empty set is refused at once with the named 403, and
     otherwise a branch-scoped caller's lookup is restricted to `branch_id IN (visible)` in the
     query, so the store never answers for an invisible row and a branchless journal is invisible
     to it. A branch-scoped caller gets 403 both for an unknown id and for a foreign journal (ADR
     0030, point 5); a tenant-wide caller gets 404 for an unknown id.
   - This makes `BRANCH_MANAGER`'s seeded `accounting_report.view` effective without a migration
     (the report reads below, #52 PR 7); the journal reads do not affect it, as it holds no
     `journal.view`.
   - **Amendment, report reads (PR 7):** the report services (`LedgerReportingService`,
     `FinancialStatementService`) ask `accounting_report.view` through a private
     `requireReportView`: `requireBranchPermission` with a `branch_id`, the tenant check without
     one, before the branch is validated against the tenant. The check is in the services, not
     the controller, which carries no `@PreAuthorize` view gate (a coarse authority would test the
     selected branch's authority set). A branch-scoped reader gets one identical 403 for an
     unknown branch, another branch, a suspended branch and the tenant-wide report, and the
     figures of a branch report are that branch's alone. Integration tests cover the matrix
     down to a real seeded `BRANCH_MANAGER` grant.
     Configuration reads (chart, calendar, rules, reconciliation) stay tenant-wide. The stale KDoc
     on `AccountingPermissionGuard.requireBranchPermission` is corrected.

10. **No tolerance and no identity in a request (D10).** An ArchUnit rule over
    `accounting.adapter.inbound.web.dto` refuses fields named `tolerance*`, `actor*`,
    `organisation*`, `requested_by` and `decided_by`. The identity comes from the ambient context
    (item 1), and the tolerance is policy (ADR 0046). A caller can therefore choose neither.

11. **Out of scope for v1 (D11).** The following get no route:
    - the daily-balance rebuild trigger. Its history, `GET /daily-balance-rebuilds`, is in scope;
    - any arbitrary posting-package endpoint. `PostingService.post` gets no route;
    - unrestricted exports (the one bounded export is owner decision Q4);
    - a sub-ledger statement route, because no provider exists yet.

    The actor binding of the sub-ledger statement token is not deferred. It is a small change with
    its own test, and it closes the follow-up from #403, so it ships in PR 7 (Q7, a default the
    owner has not yet confirmed).
    - **Amendment (PR 7):** `SubledgerStatementRequest` and `SubledgerStatementScope` carry the
      caller's `actorId`, sealed into the page token with the position, branch and window, so a
      token issued to one actor is refused for another with the statement walk's own
      `accounting.statement_cursor_invalid`, as the ledger cursor refuses a foreign actor. There
      is still no statement route.
    - **Amendment (#439):** the first provider exists (`shares`), so the first statement route does
      too: `GET /api/v1/share-accounts/{share_account_id}/statement`, owned by the module whose
      positions it states. Accounting still serves none of its own.

12. **Rate limits (D12).** Reports and journal search get a new `accounting-report` policy,
    proposed at 60 requests a minute per tenant, ordered before `GET /api/v1/**`. A trial-balance
    export, if it ships, uses the existing `tenant-export` policy. The closed enum and
    `application.yaml` change together.
    - **Amendment (PR 7):** the policy is `accounting-report`
      (`RateLimitPolicyId.ACCOUNTING_REPORT`), 60 a minute (capacity 60, refill 60 per 1 minute,
      `FINAXIS_RATE_LIMIT_ACCOUNTING_REPORT_*`),
      keyed like every policy per user and tenant. Two rules precede `GET /api/v1/**`, in the
      `application.yaml` and in the code defaults (`RateLimitPropertiesTests` pins their order):
      `GET /api/v1/accounting/reports/**` and the exact `GET /api/v1/accounting/journals`. The
      exact path is the journal search only; a journal's detail, number and lineage
      (`/journals/{id}`) deliberately stay `tenant-read`, being single-row reads.

## Owner decisions of 2026-12-12

- **Branch rule (Q1).** Reads are branch-aware and writes are tenant-wide (decision 9).
  `BRANCH_MANAGER`'s `accounting_report.view` becomes effective for its own branch.
- **Money (Q3).** The stored value is sent as a plain decimal string, unrounded (decision 5).
- **Export (Q4).** One bounded trial-balance CSV export ships in #52, in PR 8. It enforces
  `accounting_report.export`, which is separate from view. That PR removes the code's
  `KNOWINGLY_UNENFORCED` entry.

  **Shipped (PR 8).** `GET /api/v1/accounting/reports/trial-balance/export`, served by
  `TrialBalanceExportService` (it checks `accounting_report.export` first, branch-aware like the
  report's view check, then builds the report through `LedgerReportingService.trialBalance`, so the
  window, snapshot and balanced proof are the report's own). The cap is
  `finaxis.accounting.report-export-max-rows` (default 10,000, ceiling 100,000); more rows is 400
  `accounting.report_export_too_large`, refused before the body exists, never truncated (the
  audit export's `audit.export_too_large` precedent). The cap bounds the **file** (and the memory
  of rendering it), not the report read: `LedgerReportingService.trialBalance` builds the full
  `TrialBalance` first, exactly as the uncapped JSON route does. The refusal's remedy is naming a
  branch; a narrower window seldom removes rows, since every account with an opening balance
  appears. One `accounting_report.export` audit row (`MEDIUM`) per file, through
  `AccountingAuditCommands`, with `fromDate`, `endDate` and `lineCount` (the existing keys; the
  allow-list is unchanged). Permission and scope refusals write none, as for every accounting
  read; an over-cap refusal writes one `FAILURE` row (same action, resource and branch, the actual
  `lineCount`), recorded independently so the 400 cannot drop it, as `audit.export` does (ADR
  0039). The route always answers `text/csv` whatever `Accept` says; an error is
  `application/problem+json`. The route maps to `tenant-export`, ahead of the
  `accounting-report` rule. `KNOWINGLY_UNENFORCED` is now empty; the mechanism stays.
- **Delivery (Q5).** A nine-PR stack, each PR a single conventional commit on its base, green on
  its own base before the next one is pushed:
  - PR 0, `docs(adr)`: this ADR, and the amendment of `docs/api/foundation-api.md`;
  - PR 1, the chart of accounts API;
  - PR 2, the fiscal calendar and period-close API;
  - PR 3, the posting-rule API;
  - PR 4, the manual-journal API;
  - PR 5, the journal search, detail and reversal API;
  - PR 6, the reconciliation API;
  - PR 7, the report API;
  - PR 8, the bounded trial-balance export (shipped).

  The stack adds zero Flyway migrations.

Still open. The recommendation below applies unless the owner says otherwise:

- **PLATFORM (Q2).** Refuse the `PLATFORM` organisation (decision 1).
- **Control accounts (Q6).** A `control=true` filter on `GET /gl-accounts`, not a separate route.
- **Statement token (Q7).** The actor binding ships in PR 7 (decision 11).

## Consequences

Positive:

- The caller, transaction, money, pagination, date and error rules are fixed before the first
  route. Each later PR applies them rather than deciding them again.
- `BRANCH_MANAGER`'s accounting report grant starts to mean something, with no migration.
- The stack needs no migration. The indexes it reads already exist.

Negative:

- Every accounting mutation is SERIALIZABLE. #419 (cross-tenant conflicts on `reference_sequence`)
  bears on the posting routes. The API exposes that cost but does not fix it, and the 409
  retry-exhausted answer is documented.
- The journal search is bounded to 366 days on an existing index. A branch filter is a residual
  predicate inside that window. PR 5 measures it with `EXPLAIN` in a test, as
  `AuditQueryPlanTests` does.
- Branch-aware reads add a branch check before each report and journal read.
- The keyset envelope sits beside the offset `ApiPage`, so the API has two page shapes.

What later PRs must do:

- Each PR adds `@GatedRead` to the existing reads its routes call, and gives each new list service
  its own authorisation.
- Each PR updates `docs/api/foundation-api.md` with an "Accounting" section for its routes.
- PR 1 and PR 7 update `scripts/local-smoke.sh` (one read and one idempotent write).
- PR 1 and the last PR update the "Implementation status" section of `CLAUDE.md`, and the #52
  checklist is updated in every PR.
- PR 1 adds the accounting web dependencies and the `AccountingContextLookup` allow-list entry.
- Every route reads its created row back by key, never as "the first page".
- Public read-model and lineage DTOs are allow-listed field by field and never expose
  `posting_request.request_fingerprint` or raw facts.

## Not covered

- The throughput of SERIALIZABLE posting (#419).
- A tenant-level approval of a reconciliation tolerance. ADR 0046 defers it, and this surface does
  not add it.
- Routes for year-end close. ADR 0049 (proposed) makes the final period's close the year-end
  close, so the close route in PR 2 would carry it.
- Any export beyond the one bounded trial-balance CSV.
