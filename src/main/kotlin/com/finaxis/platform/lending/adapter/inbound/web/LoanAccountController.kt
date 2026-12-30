package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanAccountResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanChangeResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanClearanceResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanDeductionResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanDisbursementResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanInstalmentResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanMovementResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.accounts.LoanFilter
import com.finaxis.platform.lending.application.query.LoanAccountQueryService
import com.finaxis.platform.lending.domain.LoanStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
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

private const val NOT_FOUND =
    "No such loan; answered only to a tenant-wide holder. Any other caller gets the 403 for an " +
        "unknown or invisible one."

/**
 * The loans of a society (#609, ADR 0069 N9). The reads carry no `@PreAuthorize`: the
 * target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOANS, version = ApiPaths.VERSION)
@Tag(name = "Loans", description = "Loans, their schedules and what happened to them (#609)")
@SecurityRequirement(name = "bearer-key")
@Validated
class LoanAccountController(
    private val loans: LoanAccountQueryService,
) {
    /** Lists them. */
    @GetMapping
    @Operation(
        summary = "List loans",
        description =
            "Lists the loans of the branches you may see, newest first, each with what is owed. " +
                "Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(
            responseCode = "400",
            description = "A filter, the page or the size is not admissible",
        ),
    )
    @Suppress("LongParameterList") // One query parameter each.
    fun list(
        @RequestParam(required = false) status: LoanStatus?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @Parameter(description = "Only those with an instalment that is late.")
        @RequestParam(defaultValue = "false") late: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanAccountResponse> {
        val filter = LoanFilter(status, memberId, branchId, late)
        val result = loans.list(LendingCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one. */
    @GetMapping("/{loan_id}")
    @Operation(
        summary = "Read a loan",
        description =
            "Returns a loan with what is owed on it and how late it is. Requires `loan.view`, " +
                "target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The loan"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun get(
        @PathVariable("loan_id") id: UUID,
    ): LoanAccountResponse = loans.get(LendingCaller.tenant(), id).toResponse()

    /** Reads what clears it. */
    @GetMapping("/{loan_id}/clearance")
    @Operation(
        summary = "Read what clears a loan today",
        description =
            "Returns what the member pays today to be rid of the loan. Interest for the time " +
                "that is left is never in it. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The amount and its parts"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
        ApiResponse(responseCode = "409", description = "The loan is closed or cancelled"),
    )
    fun clearance(
        @PathVariable("loan_id") id: UUID,
    ): LoanClearanceResponse {
        val (loan, clearance) = loans.clearance(LendingCaller.tenant(), id)
        return clearance.toResponse(loan.id, loan.currencyCode)
    }

    /** Reads its schedule. */
    @GetMapping("/{loan_id}/schedule")
    @Operation(
        summary = "Read a loan's schedule",
        description =
            "Returns the instalments of the schedule that runs, or of the earlier " +
                "`schedule_version`, in order. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(responseCode = "400", description = "The page or the size is not admissible"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun schedule(
        @PathVariable("loan_id") id: UUID,
        @Parameter(description = "A version that the loan has or had; omitted, the running one.")
        @RequestParam(name = "schedule_version", required = false) scheduleVersion: Int?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanInstalmentResponse> {
        val (loan, result) = loans.schedule(LendingCaller.tenant(), id, scheduleVersion, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(loan.currencyCode) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads the schedules that were replaced. */
    @GetMapping("/{loan_id}/changes")
    @Operation(
        summary = "List the new schedules of a loan",
        description =
            "Returns each time a decision gave the loan another schedule, newest first, with " +
                "how late it was. An early repayment that made a new one is not among them. " +
                "Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(responseCode = "400", description = "The page or the size is not admissible"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun changes(
        @PathVariable("loan_id") id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanChangeResponse> {
        val result = loans.changes(LendingCaller.tenant(), id, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads where an employer deducted something else than asked. */
    @GetMapping("/{loan_id}/deductions")
    @Operation(
        summary = "List an employer's deductions that differ",
        description =
            "Returns the months since the loan was paid out in which an employer of its member " +
                "paid something else than it was asked to, latest first. The amounts are of all " +
                "that was to be deducted for the member, not of this loan alone. Requires " +
                "`loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(responseCode = "400", description = "The page or the size is not admissible"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun deductions(
        @PathVariable("loan_id") id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanDeductionResponse> {
        val result = loans.deductions(LendingCaller.tenant(), id, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads its movements. */
    @GetMapping("/{loan_id}/movements")
    @Operation(
        summary = "List what happened to a loan",
        description =
            "Returns payouts, repayments, charges and whatever was undone, newest first, each " +
                "with its journal. The interest of each day is not among them. Requires " +
                "`loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(responseCode = "400", description = "The page or the size is not admissible"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun movements(
        @PathVariable("loan_id") id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanMovementResponse> {
        val (loan, result) = loans.movements(LendingCaller.tenant(), id, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(loan.currencyCode) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads its payouts. */
    @GetMapping("/{loan_id}/disbursements")
    @Operation(
        summary = "List a loan's payouts",
        description =
            "Returns each payout with what was held back and the way it went, newest first; one " +
                "that never reached the member is RETURNED. Requires `loan.view`, target-aware.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "A page"),
        ApiResponse(responseCode = "400", description = "The page or the size is not admissible"),
        ApiResponse(responseCode = "404", description = NOT_FOUND),
    )
    fun disbursements(
        @PathVariable("loan_id") id: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<LoanDisbursementResponse> {
        val (loan, result) = loans.disbursements(LendingCaller.tenant(), id, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse(loan.currencyCode) },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
