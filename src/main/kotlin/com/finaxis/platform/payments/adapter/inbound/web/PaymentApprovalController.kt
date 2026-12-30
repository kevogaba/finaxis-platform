package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PendingPaymentApprovalCountResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.PendingPaymentApprovalResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.approval.PaymentApprovalCriteria
import com.finaxis.platform.payments.application.approval.PaymentApprovalQueryService
import com.finaxis.platform.payments.application.approval.PaymentApprovalType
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
 * What waits for a decision in payments, of every kind. There is deliberately no `@PreAuthorize`:
 * any one of the approve permissions opens the list, so the `@GatedRead` service methods decide
 * which kinds the caller sees and refuse who holds none.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PAYMENT_APPROVALS, version = ApiPaths.VERSION)
@Tag(name = "Payment approvals", description = "What waits for a decision in payments")
@SecurityRequirement(name = "bearer-key")
class PaymentApprovalController(
    private val reads: PaymentApprovalQueryService,
) {
    /** Lists what waits for the caller's decision. */
    @GetMapping
    @Operation(
        summary = "List what waits for a decision in payments",
        description =
            "Every request in payments that the caller may decide, at the branches where they " +
                "may: what holds up a teller first, then the oldest request first, optionally " +
                "of one `type`. The caller's own requests are left out; `own` lists only those. " +
                "An amount limit can still refuse the decision, which is taken on the " +
                "record's own route.",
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
        @RequestParam(required = false) type: PaymentApprovalType?,
        @Parameter(description = "Only what is of this branch, so no batch and no check-off.")
        @RequestParam(name = "branch_id", required = false)
        branchId: UUID?,
        @Parameter(description = "Only the caller's own requests, instead of everybody else's.")
        @RequestParam(defaultValue = "false")
        own: Boolean,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PendingPaymentApprovalResponse> {
        val result =
            reads.list(
                PaymentCaller.tenant(),
                PaymentApprovalCriteria(type, branchId, own),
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
        summary = "Count what waits for a decision in payments",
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
    ): PendingPaymentApprovalCountResponse {
        val byType = reads.counts(PaymentCaller.tenant(), own)
        return PendingPaymentApprovalCountResponse(byType.values.sum(), byType)
    }
}
