package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.PendingLoanApprovalCountResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.PendingLoanApprovalResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.approval.LoanApprovalCriteria
import com.finaxis.platform.lending.application.approval.LoanApprovalQueryService
import com.finaxis.platform.lending.application.approval.LoanApprovalType
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * What waits for a decision in lending, of every kind. There is deliberately no
 * `@PreAuthorize`: any one of the approve permissions opens the list, so the `@GatedRead` service
 * methods decide which kinds the caller sees and refuse who holds none.
 */
@RestController
@RequestMapping(ApiPaths.Routes.LOAN_APPROVALS, version = ApiPaths.VERSION)
@Tag(name = "Loan approvals", description = "What waits for a decision in lending")
@SecurityRequirement(name = "bearer-key")
class LoanApprovalController(
    private val reads: LoanApprovalQueryService,
) {
    /** Lists what waits for the caller's decision. */
    @GetMapping
    @Operation(
        summary = "List what waits for a decision in lending",
        description =
            "Every request in lending that the caller may decide, at the branches " +
                "where they may: the oldest request first, optionally of one `type`. The " +
                "caller's own requests are left out; `own` lists only those. Applications are " +
                "decided in their own list (`waiting_for_me`), and paying a loan from " +
                "deposits or shares waits in the lists of those offsets. " +
                "The decision is taken on the record's own route.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Approval page"),
        ApiResponse(responseCode = "400", description = "The page, size or type is not valid"),
        ApiResponse(
            responseCode = "403",
            description = "The caller may decide none of the types, or not the one asked for",
        ),
    )
    fun list(
        @RequestParam(required = false) type: LoanApprovalType?,
        @Parameter(description = "Only what is of this branch, so waivers alone.")
        @RequestParam(name = "branch_id", required = false)
        branchId: UUID?,
        @Parameter(description = "Only the caller's own requests, instead of everybody else's.")
        @RequestParam(defaultValue = "false")
        own: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PendingLoanApprovalResponse> {
        val result =
            reads.list(
                LendingCaller.tenant(),
                LoanApprovalCriteria(type, branchId, own),
                page,
                size,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Counts what waits for the caller's decision. */
    @GetMapping("/pending-count")
    @Operation(
        summary = "Count what waits for a decision in lending",
        description =
            "The number of requests the list holds, in all and by type. A type the caller may " +
                "not decide is absent.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Approval counts"),
        ApiResponse(
            responseCode = "403",
            description = "The caller may decide none of the types",
        ),
    )
    fun pendingCount(
        @Parameter(description = "Only the caller's own requests, instead of everybody else's.")
        @RequestParam(defaultValue = "false")
        own: Boolean,
    ): PendingLoanApprovalCountResponse {
        val byType = reads.counts(LendingCaller.tenant(), own)
        return PendingLoanApprovalCountResponse(byType.values.sum(), byType)
    }
}
