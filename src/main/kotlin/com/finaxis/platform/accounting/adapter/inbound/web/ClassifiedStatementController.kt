package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.adapter.inbound.web.dto.CashFlowStatementResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.ChangesInEquityResponse
import com.finaxis.platform.accounting.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementQuery
import com.finaxis.platform.accounting.application.reporting.ClassifiedStatementService
import com.finaxis.platform.common.web.versioning.ApiPaths
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val DATE_PATTERN = "^\\d{2}-\\d{2}-\\d{4}$"
private const val RULES =
    " over either one `fiscal_period_id` or `from` and `to` (dd-MM-yyyy, at most 366 days), " +
        "never both. Every applicable account must be classified. Both sets of figures use the " +
        "current classification. `comparative=true` adds the same statement a year earlier. " +
        "Needs `accounting_report.view`: tenant-wide without `branch_id`, at that branch with one."
private const val REFUSALS =
    "Both or neither of a period and a window, a window reversed or over 366 days, a branch " +
        "that is not the tenant's, an unclassified account " +
        "(accounting.statement_accounts_unclassified), or a language the pack cannot label " +
        "(accounting.statement_language_unavailable)"

/**
 * The two statements read through the classifications (#526): the cash flow and the changes in
 * equity. Beside [ReportController], on the same base path and under the same rules: no
 * `@PreAuthorize` view gate, the service decides from the grants alone (ADR 0051 decision 9).
 */
@RestController
@RequestMapping(ApiPaths.Routes.ACCOUNTING_REPORTS, version = ApiPaths.VERSION)
@Tag(name = "Accounting reports", description = "Trial balance, ledger and statement APIs")
@SecurityRequirement(name = "bearer-key")
class ClassifiedStatementController(
    private val statements: ClassifiedStatementService,
    private val contexts: AccountingContextLookup,
) {
    /** The indirect-method cash flow of a fiscal period or a date window. */
    @GetMapping("/cash-flow-statement")
    @Operation(
        summary = "Cash flow statement",
        description = "The indirect-method cash flow$RULES",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Cash flow statement",
            content = [Content(schema = Schema(implementation = CashFlowStatementResponse::class))],
        ),
        ApiResponse(responseCode = "400", description = "Malformed date or identifier"),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
        ),
        ApiResponse(responseCode = "404", description = "No such fiscal period"),
        ApiResponse(
            responseCode = "409",
            description =
                "No regulatory pack in force (accounting.classification_pack_missing), or the " +
                    "statement does not reconcile (accounting.cash_flow_unreconciled)",
        ),
        ApiResponse(responseCode = "422", description = REFUSALS),
    )
    @Suppress("LongParameterList")
    fun cashFlowStatement(
        @Parameter(description = "Report this fiscal period; then `from` and `to` are absent.")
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
            description = "Last posting date, dd-MM-yyyy, strict.",
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-12-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = "Only this branch; a branch-scoped caller must pass it.")
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
        @Parameter(description = "A language of the tenant's pack; absent: its default.")
        @RequestParam(required = false, name = "language_code")
        languageCode: String?,
        @Parameter(description = "Also the same statement a year earlier.")
        @RequestParam(required = false)
        comparative: Boolean?,
    ): CashFlowStatementResponse =
        statements
            .cashFlowStatement(
                query(Asked(fiscalPeriodId, from, to, branchId, languageCode, comparative)),
            ).toResponse()

    /** The changes in equity of a fiscal period or a date window. */
    @GetMapping("/changes-in-equity")
    @Operation(
        summary = "Statement of changes in equity",
        description = "The changes in equity$RULES",
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "Changes in equity",
            content = [Content(schema = Schema(implementation = ChangesInEquityResponse::class))],
        ),
        ApiResponse(responseCode = "400", description = "Malformed date or identifier"),
        ApiResponse(
            responseCode = "403",
            description = "Missing permission: accounting_report.view",
        ),
        ApiResponse(responseCode = "404", description = "No such fiscal period"),
        ApiResponse(
            responseCode = "409",
            description =
                "No regulatory pack in force (accounting.classification_pack_missing), or the " +
                    "statement does not reconcile (accounting.changes_in_equity_unreconciled)",
        ),
        ApiResponse(responseCode = "422", description = REFUSALS),
    )
    @Suppress("LongParameterList")
    fun changesInEquity(
        @Parameter(description = "Report this fiscal period; then `from` and `to` are absent.")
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
            description = "Last posting date, dd-MM-yyyy, strict.",
            schema = Schema(type = "string", pattern = DATE_PATTERN),
            example = "31-12-2027",
        )
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = "Only this branch; a branch-scoped caller must pass it.")
        @RequestParam(required = false, name = "branch_id")
        branchId: UUID?,
        @Parameter(description = "A language of the tenant's pack; absent: its default.")
        @RequestParam(required = false, name = "language_code")
        languageCode: String?,
        @Parameter(description = "Also the same statement a year earlier.")
        @RequestParam(required = false)
        comparative: Boolean?,
    ): ChangesInEquityResponse =
        statements
            .changesInEquity(
                query(Asked(fiscalPeriodId, from, to, branchId, languageCode, comparative)),
            ).toResponse()

    /** The window and presentation a request asked for, before the caller is known. */
    private data class Asked(
        val fiscalPeriodId: UUID?,
        val from: String?,
        val to: String?,
        val branchId: UUID?,
        val languageCode: String?,
        val comparative: Boolean?,
    )

    private fun query(asked: Asked): ClassifiedStatementQuery {
        val context = contexts.requireTenantContext()
        return ClassifiedStatementQuery(
            organisationId = context.organisationId,
            actorId = context.actorId,
            branchId = asked.branchId,
            fiscalPeriodId = asked.fiscalPeriodId,
            fromDate = asked.from?.let { parseQueryDate(it, "from") },
            toDate = asked.to?.let { parseQueryDate(it, "to") },
            languageCode = asked.languageCode,
            comparative = asked.comparative ?: false,
        )
    }
}
