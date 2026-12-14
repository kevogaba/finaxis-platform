package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountLedgerPageResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.AccountRollupResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.BalanceSheetResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.IncomeStatementResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.TrialBalanceResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toRollupResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reporting.AccountLedgerQuery
import com.finaxis.platform.accounting.application.reporting.AccountRollupQuery
import com.finaxis.platform.accounting.application.reporting.BalanceSheetQuery
import com.finaxis.platform.accounting.application.reporting.FinancialStatementService
import com.finaxis.platform.accounting.application.reporting.IncomeStatementQuery
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.common.web.api.ApiProblem
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * REST controller for the accounting reports: the trial balance, an account's ledger, the chart
 * roll-up, the balance sheet and the income statement (ADR 0051, issue #52).
 *
 * **Every route is branch-aware and carries no `@PreAuthorize` view gate** (ADR 0051 decision 9,
 * ADR 0030 point 5): a coarse `hasAuthority('accounting_report.view')` would test the selected
 * branch's authority set and refuse a caller who holds the view through a role scoped to another
 * branch, so the services decide from the grants alone (`requireReportView`). With `branch_id` the
 * caller needs the view at that branch (the seeded `BRANCH_MANAGER` has it at its own `ACTIVE`
 * branch), asked before the branch is looked up; without one, tenant-wide.
 *
 * The caller is the ambient context, never a parameter. Dates are strict `dd-MM-yyyy` and every
 * window is bounded by the services' `ReportWindowPolicy`. Money is a plain decimal string, never
 * rescaled. A ledger page's cursor is the service's sealed, caller-bound token, passed through
 * untouched.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_REPORTS, version = ApiPaths.VERSION)
@Tag(name = "Accounting reports", description = "Trial balance, ledger and statement APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
// Required endpoint-level OpenAPI response documentation is intentionally colocated.
@Suppress("LargeClass", "TooManyFunctions")
class ReportController(
    private val contexts: AccountingContextLookup,
    private val ledgerReports: LedgerReportingService,
    private val statements: FinancialStatementService,
) {
    /** The trial balance of a fiscal period or a date window, optionally of one branch. */
    @GetMapping("/trial-balance")
    @Operation(
        summary = "Trial balance",
        description =
            "Every account with a balance over either one `fiscal_period_id` or `from` and `to` " +
                "(dd-MM-yyyy, at most 366 days), never both. Proven balanced or refused. Needs " +
                "`accounting_report.view`: tenant-wide without `branch_id`, at that branch with " +
                "one. Amounts are plain decimal strings in the functional currency, named by " +
                "`functional_currency_code`, and each line also carries the account's own " +
                "currency (`account_currency_code`) with its opening, movements and closing in " +
                "it (`account_currency_*`); the totals are functional only.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Trial balance",
            content = [Content(schema = Schema(implementation = TrialBalanceResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Malformed date or identifier",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such fiscal period",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The ledger does not balance (accounting.trial_balance_unbalanced)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Both or neither of a period and a window, a window reversed or over 366 days, " +
                    "or a branch that is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun trialBalance(
        @Parameter(description = "Report this fiscal period; then `from` and `to` are absent.")
        @RequestParam(required = false, name = "fiscal_period_id")
        fiscalPeriodId: UUID?,
        @Parameter(
            description = FROM_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "01-01-2027",
        )
        @RequestParam(required = false)
        from: String?,
        @Parameter(
            description = TO_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): TrialBalanceResponse {
        val context = contexts.requireTenantContext()
        return ledgerReports
            .trialBalance(
                TrialBalanceQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    branchId = branchId,
                    fiscalPeriodId = fiscalPeriodId,
                    fromDate = from?.let { parseQueryDate(it, "from") },
                    toDate = to?.let { parseQueryDate(it, "to") },
                ),
            ).toResponse()
    }

    /** One keyset page of an account's ledger, with a running balance. */
    @GetMapping("/gl-accounts/{id}/ledger")
    @Operation(
        summary = "Account ledger",
        description =
            "The lines posted to one account from `from` to `to` (dd-MM-yyyy, at most 366 " +
                "days), oldest first, with the opening balance, each line's running balance and " +
                "the closing balance of the page, in the functional currency and beside it in " +
                "the account's own currency (`account_currency_*`, equal to the functional " +
                "figures for a functional-currency account). `cursor` is the `next_cursor` of " +
                "the previous page: an opaque token sealed for this caller, account, branch " +
                "and window, sent back unchanged with the same filters. A token that was " +
                "forged, expired or issued for another walk is refused, and a walk the ledger " +
                "outran (a line recorded behind the cursor) is refused as stale; restart from " +
                "the first page. " +
                "Needs `accounting_report.view`: tenant-wide without `branch_id`, at that " +
                "branch with one.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Ledger page",
            content = [Content(schema = Schema(implementation = AccountLedgerPageResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Missing or malformed date or identifier, or a page size out of range",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Window reversed or over 366 days, a branch that is not the tenant's, or an " +
                    "invalid or stale cursor",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    @Suppress("LongParameterList")
    fun accountLedger(
        @Parameter(description = "The account whose ledger is read.")
        @PathVariable
        id: UUID,
        @Parameter(
            description = FROM_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "01-01-2027",
        )
        @RequestParam
        from: String,
        @Parameter(
            description = TO_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam
        to: String,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
        @Parameter(
            description = "The `next_cursor` of the previous page; omit for the first page.",
        )
        @RequestParam(required = false)
        cursor: String?,
        @Parameter(description = "Page size, at least 1 and at most the platform maximum.")
        @RequestParam(required = false)
        size: Int?,
    ): AccountLedgerPageResponse {
        val context = contexts.requireTenantContext()
        return ledgerReports
            .accountLedger(
                AccountLedgerQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    accountId = id,
                    fromDate = parseQueryDate(from, "from"),
                    toDate = parseQueryDate(to, "to"),
                    branchId = branchId,
                    cursor = cursor?.takeIf { it.isNotEmpty() },
                    pageSize = size,
                ),
            ).toResponse()
    }

    /** The chart beneath a root with each node's own and subtree movement. */
    @GetMapping("/account-rollup")
    @Operation(
        summary = "Chart roll-up",
        description =
            "The chart beneath `root_account_id` (the whole chart when absent) in code order, " +
                "each node with its depth, its own movement and its subtree's, over either one " +
                "`fiscal_period_id` or `from` and `to` (at most 366 days), never both. Signed: " +
                "debit positive. Needs `accounting_report.view`: tenant-wide without " +
                "`branch_id`, at that branch with one.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Roll-up",
            content = [Content(schema = Schema(implementation = AccountRollupResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Malformed date or identifier",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such fiscal period or root account",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Both or neither of a period and a window, a window reversed or over 366 days, " +
                    "or a branch that is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    @Suppress("LongParameterList")
    fun accountRollup(
        @Parameter(description = "Roll up the subtree of this account; absent: the whole chart.")
        @RequestParam(required = false, name = "root_account_id")
        rootAccountId: UUID?,
        @Parameter(description = "Report this fiscal period; then `from` and `to` are absent.")
        @RequestParam(required = false, name = "fiscal_period_id")
        fiscalPeriodId: UUID?,
        @Parameter(
            description = FROM_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "01-01-2027",
        )
        @RequestParam(required = false)
        from: String?,
        @Parameter(
            description = TO_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): AccountRollupResponse {
        val context = contexts.requireTenantContext()
        return ledgerReports
            .rollup(
                AccountRollupQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    rootAccountId = rootAccountId,
                    branchId = branchId,
                    fiscalPeriodId = fiscalPeriodId,
                    fromDate = from?.let { parseQueryDate(it, "from") },
                    toDate = to?.let { parseQueryDate(it, "to") },
                ),
            ).toRollupResponse()
    }

    /** The balance sheet at one date, optionally of one branch. */
    @GetMapping("/balance-sheet")
    @Operation(
        summary = "Balance sheet",
        description =
            "Assets, liabilities, equity and current earnings as of `as_of` (dd-MM-yyyy), " +
                "proven balanced or refused. **Current earnings is profit since inception**: " +
                "until a year-end close exists (#370) nothing closes income and expense into " +
                "equity. Needs `accounting_report.view`: tenant-wide without `branch_id`, at " +
                "that branch with one.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Balance sheet",
            content = [Content(schema = Schema(implementation = BalanceSheetResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Missing or malformed date or identifier",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description = "The ledger for this scope does not balance",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description = "A branch that is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun balanceSheet(
        @Parameter(
            description = "The date the sheet is as of, dd-MM-yyyy, strict.",
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam(name = "as_of")
        asOf: String,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): BalanceSheetResponse {
        val context = contexts.requireTenantContext()
        return statements
            .balanceSheet(
                BalanceSheetQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    asOfDate = parseQueryDate(asOf, "as_of"),
                    branchId = branchId,
                ),
            ).toResponse()
    }

    /** The income statement of a fiscal period or a date window, optionally of one branch. */
    @GetMapping("/income-statement")
    @Operation(
        summary = "Income statement",
        description =
            "Income, expenses and net income over either one `fiscal_period_id` or `from` and " +
                "`to` (dd-MM-yyyy, at most 366 days), never both. Needs " +
                "`accounting_report.view`: tenant-wide without `branch_id`, at that branch " +
                "with one.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Income statement",
            content = [Content(schema = Schema(implementation = IncomeStatementResponse::class))],
        ),
        ApiResponse(
            responseCode = "400",
            description = "Malformed date or identifier",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such fiscal period",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "Both or neither of a period and a window, a window reversed or over 366 days, " +
                    "or a branch that is not the tenant's",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun incomeStatement(
        @Parameter(description = "Report this fiscal period; then `from` and `to` are absent.")
        @RequestParam(required = false, name = "fiscal_period_id")
        fiscalPeriodId: UUID?,
        @Parameter(
            description = FROM_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "01-01-2027",
        )
        @RequestParam(required = false)
        from: String?,
        @Parameter(
            description = TO_DESCRIPTION,
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = BRANCH_DESCRIPTION)
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): IncomeStatementResponse {
        val context = contexts.requireTenantContext()
        return statements
            .incomeStatement(
                IncomeStatementQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    branchId = branchId,
                    fiscalPeriodId = fiscalPeriodId,
                    fromDate = from?.let { parseQueryDate(it, "from") },
                    toDate = to?.let { parseQueryDate(it, "to") },
                ),
            ).toResponse()
    }

    private companion object {
        const val FROM_DESCRIPTION = "First posting date, dd-MM-yyyy, strict."
        const val TO_DESCRIPTION =
            "Last posting date, dd-MM-yyyy, strict; at most 366 days after `from`."
        const val BRANCH_DESCRIPTION =
            "Only this branch. A branch-scoped caller must pass it, and needs " +
                "`accounting_report.view` at that branch."
        const val DATE_PATTERN = "^\\d{2}-\\d{2}-\\d{4}$"
    }
}
