package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reporting.TrialBalanceExportService
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.common.web.api.ApiDateFormats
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
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * REST controller for the one accounting export: the trial balance as CSV (ADR 0051, owner
 * decision Q4, issue #52).
 *
 * It takes exactly the trial-balance route's parameters and is authorised by its own permission,
 * `accounting_report.export`, checked first by [TrialBalanceExportService] and branch-aware like
 * the reports: no `@PreAuthorize` gate (a coarse authority would test the selected branch's set).
 * The caller is the ambient context, never a parameter. The file is built whole, after the row cap
 * is checked, so a refusal is a real status code and never a partial body.
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_REPORTS, version = ApiPaths.VERSION)
@Tag(name = "Accounting reports", description = "Trial balance, ledger and statement APIs")
@SecurityRequirement(name = "bearer-key")
@Validated
class TrialBalanceExportController(
    private val contexts: AccountingContextLookup,
    private val exports: TrialBalanceExportService,
) {
    /** The trial balance of a fiscal period or a date window, as a CSV attachment. */
    @GetMapping("/trial-balance/export")
    @Operation(
        summary = "Export the trial balance as CSV",
        description =
            "The trial balance, over either one `fiscal_period_id` or `from` and `to` " +
                "(dd-MM-yyyy, at most 366 days), never both, optionally of one `branch_id`, as " +
                "`text/csv; charset=UTF-8` (RFC 4180, CRLF records, a header row). Needs " +
                "`accounting_report.export` and its view `accounting_report.view`: tenant-wide " +
                "without `branch_id`, at that branch with one. Columns, in order: account_id, " +
                "account_code, account_name, account_class, opening_signed, debit_movement, " +
                "credit_movement, closing_signed, closing_debit, closing_credit, " +
                "account_currency_code, account_currency_opening_signed, " +
                "account_currency_debit_movement, account_currency_credit_movement, " +
                "account_currency_closing_signed; amounts are plain decimal strings, as in the " +
                "JSON report: the six amounts up to closing_credit in the functional currency, " +
                "the last four in the account's own currency. A text cell starting with = + - @ " +
                "TAB or CR is prefixed with a single quote. More " +
                "accounts than `finaxis.accounting.report-export-max-rows` (10,000 by default) " +
                "is refused with `accounting.report_export_too_large`, never truncated. Each " +
                "export writes one `accounting_report.export` audit row (scope and row count, " +
                "never contents), and an over-cap refusal one `FAILURE` row. The route always " +
                "answers `text/csv` whatever `Accept` says; an error is " +
                "`application/problem+json`. Rate-limited by `tenant-export`.",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The CSV file, as an attachment named trial-balance-<from>-<to>.csv",
            content = [Content(mediaType = "text/csv", schema = Schema(type = "string"))],
        ),
        ApiResponse(
            responseCode = "400",
            description =
                "Malformed date or identifier, or more accounts than one export may hold " +
                    "(accounting.report_export_too_large: name a branch)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description =
                "Missing permission: accounting_report.export (or its view)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No such fiscal period",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The ledger does not balance (accounting.trial_balance_unbalanced)",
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
        ApiResponse(
            responseCode = "429",
            description =
                "Over the `tenant-export` rate limit (5 a minute by default)",
            content = [
                Content(
                    mediaType = "application/problem+json",
                    schema = Schema(implementation = ApiProblem::class),
                ),
            ],
        ),
    )
    fun exportTrialBalance(
        @Parameter(description = "Export this fiscal period; then `from` and `to` are absent.")
        @RequestParam(required = false, name = "fiscal_period_id")
        fiscalPeriodId: UUID?,
        @Parameter(
            description = "First posting date, dd-MM-yyyy, strict.",
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "01-01-2027",
        )
        @RequestParam(required = false)
        from: String?,
        @Parameter(
            description = "Last posting date, dd-MM-yyyy, strict; at most 366 days after `from`.",
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-01-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(
            description =
                "Only this branch. A branch-scoped caller must pass it, and needs " +
                    "`accounting_report.export` at that branch.",
        )
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
    ): ResponseEntity<String> {
        val context = contexts.requireTenantContext()
        val trialBalance =
            exports.exportTrialBalance(
                TrialBalanceQuery(
                    organisationId = context.organisationId,
                    actorId = context.actorId,
                    branchId = branchId,
                    fiscalPeriodId = fiscalPeriodId,
                    fromDate = from?.let { parseQueryDate(it, "from") },
                    toDate = to?.let { parseQueryDate(it, "to") },
                ),
            )
        val filename =
            "trial-balance-${ApiDateFormats.DATE.format(trialBalance.fromDate)}-" +
                "${ApiDateFormats.DATE.format(trialBalance.toDate)}.csv"
        return ResponseEntity
            .ok()
            .contentType(MediaType("text", "csv", StandardCharsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$filename\"")
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .body(TrialBalanceCsv.render(trialBalance))
    }

    private companion object {
        const val DATE_PATTERN = "^\\d{2}-\\d{2}-\\d{4}$"
    }
}
