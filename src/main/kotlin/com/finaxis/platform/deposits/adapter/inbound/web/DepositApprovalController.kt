package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PendingDepositApprovalCountResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PendingDepositApprovalResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.approval.DepositApprovalCriteria
import com.finaxis.platform.deposits.application.approval.DepositApprovalQueryService
import com.finaxis.platform.deposits.application.approval.DepositApprovalType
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
 * What waits for a decision in deposits and savings, of every kind. There is deliberately no
 * `@PreAuthorize`: any one of the approve permissions opens the list, so the `@GatedRead` service
 * methods decide which kinds the caller sees and refuse who holds none.
 */
@RestController
@RequestMapping(ApiPaths.Routes.DEPOSIT_APPROVALS, version = ApiPaths.VERSION)
@Tag(name = "Deposit approvals", description = "What waits for a decision in deposits and savings")
@SecurityRequirement(name = "bearer-key")
class DepositApprovalController(
    private val reads: DepositApprovalQueryService,
) {
    /** Lists what waits for the caller's decision. */
    @GetMapping
    @Operation(
        summary = "List what waits for a decision in deposits and savings",
        description =
            "Every request in deposits and savings that the caller may decide, at the branches " +
                "where they may: the oldest request first, optionally of one `type`. The " +
                "caller's own requests are left out; `own` lists only those. Paying a loan " +
                "from an account is decided with the loan and is not here. " +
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
        @RequestParam(required = false) type: DepositApprovalType?,
        @Parameter(description = "Only what is of this branch, so no terms and no yearly interest.")
        @RequestParam(name = "branch_id", required = false)
        branchId: UUID?,
        @Parameter(description = "Only the caller's own requests, instead of everybody else's.")
        @RequestParam(defaultValue = "false")
        own: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PendingDepositApprovalResponse> {
        val result =
            reads.list(
                DepositCaller.tenant(),
                DepositApprovalCriteria(type, branchId, own),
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
        summary = "Count what waits for a decision in deposits and savings",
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
    ): PendingDepositApprovalCountResponse {
        val byType = reads.counts(DepositCaller.tenant(), own)
        return PendingDepositApprovalCountResponse(byType.values.sum(), byType)
    }
}
