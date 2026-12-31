package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.ImportLoanOpeningsRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanImportReportResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanOpeningLineResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanOpeningTotalsResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.StateLoanOpeningLinesRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.toOldLoan
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.opening.LoanOpeningImportService
import com.finaxis.platform.lending.application.opening.LoanOpeningService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** The loans that ran in the old books, behind an opening batch (#618, ADR 0069 N17). */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_OPENINGS, version = ApiPaths.VERSION)
@Tag(name = "Loan openings", description = "Loans that ran when the society moved in (#618)")
@SecurityRequirement(name = "bearer-key")
class LoanOpeningController(
    private val openings: LoanOpeningService,
    private val imports: LoanOpeningImportService,
) {
    /** Lists the detail of a batch, by the loans' old numbers. */
    @GetMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "List the old loans of an opening batch",
        description =
            "Lists what is owed on each loan on the opening date, by its old number. Requires " +
                "`opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Opening line page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun lines(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanOpeningLineResponse> {
        val result = openings.lines(LendingCaller.tenant(), batchId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Totals the detail of a batch by branch. */
    @GetMapping("/{opening_balance_batch_id}/totals")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_VIEW}')")
    @Operation(
        summary = "Total the old loans of an opening batch",
        description =
            "Returns the principal of the loans in each branch, to compare with the batch's " +
                "`LOAN_PRINCIPAL` lines, their interest, to compare with its " +
                "`ACCRUED_INTEREST_RECEIVABLE` lines, and their charges and penalties. Requires " +
                "`opening_balance.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The totals; empty without a line"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
    )
    fun totals(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
    ): LoanOpeningTotalsResponse =
        openings.totals(LendingCaller.tenant(), batchId).toResponse(batchId)

    /** States some of the loans. */
    @PutMapping("/{opening_balance_batch_id}/lines")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "State the old loans of an opening batch",
        description =
            "States what is owed on up to 500 loans on the opening date, each by its old " +
                "number, for a DRAFT batch and by its maker only. A loan stated before is " +
                "replaced, a `principal` of zero takes it out, and every other stays. One bad " +
                "line refuses them all. The batch's approval opens the loans under their old " +
                "numbers, and the batch is submitted only when these totals equal its " +
                "`LOAN_PRINCIPAL` and `ACCRUED_INTEREST_RECEIVABLE` lines. Requires " +
                "`opening_balance.prepare`.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What the whole detail now totals"),
        ApiResponse(responseCode = "403", description = "Another person made the batch"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
        ApiResponse(responseCode = "409", description = "The batch is not a draft"),
        ApiResponse(
            responseCode = "422",
            description =
                "A line is refused and named: its product is unknown or has no approved terms, " +
                    "its number is repeated or another loan has it, its member was never " +
                    "admitted or is leaving, or its amounts, dates or instalments do not fit",
        ),
    )
    fun state(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestBody @Valid request: StateLoanOpeningLinesRequest,
    ): LoanOpeningTotalsResponse {
        val lines = checkNotNull(request.lines).map { it.toOldLoan() }
        return openings
            .state(LendingCaller.tenant(), batchId, lines)
            .toResponse(batchId)
    }

    /** Checks a file of old loans and, when asked, loads it. */
    @PostMapping("/{opening_balance_batch_id}/import")
    @PreAuthorize("hasAuthority('${AccountingPermissions.OPENING_BALANCE_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Load the old loans of an opening batch from a file",
        description =
            "Reads a CSV document in the `csv` field, of at most 2,000 rows under the header " +
                "`member_number,product_code,old_loan_number,paid_out_on,original_principal," +
                "principal,accrued_interest,fees,penalties,principal_overdue," +
                "interest_overdue,overdue_since,annual_rate,instalments_left,next_due_on," +
                "times_restructured,pledged_amount`, for a DRAFT batch and by its maker only. " +
                "An empty amount or count is zero. With `check_only` it loads nothing " +
                "and says what the file holds. Otherwise it loads all of the rows or, when any " +
                "is at fault, none: read `loaded`. Rows replace what was stated for the same " +
                "loan, so a large society sends several files and a file can be sent again. " +
                "The file has no approval of its own; the batch's checker approves the " +
                "figures. Requires `opening_balance.prepare`.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What the file holds; see `loaded`"),
        ApiResponse(responseCode = "403", description = "Another person made the batch"),
        ApiResponse(responseCode = "404", description = "The tenant has no such batch"),
        ApiResponse(responseCode = "409", description = "The batch is not a draft"),
    )
    fun import(
        @PathVariable("opening_balance_batch_id") batchId: UUID,
        @RequestBody @Valid request: ImportLoanOpeningsRequest,
    ): LoanImportReportResponse =
        imports
            .import(
                LendingCaller.tenant(),
                batchId,
                checkNotNull(request.csv),
                checkNotNull(request.checkOnly),
            ).toResponse()
}
