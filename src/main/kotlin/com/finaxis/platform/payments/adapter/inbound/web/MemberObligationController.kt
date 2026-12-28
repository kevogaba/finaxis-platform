package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.MemberObligationsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.receipt.MemberObligationQueryService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * What a member can pay (ADR 0067 M5). The read carries no `@PreAuthorize`: the `@GatedRead`
 * service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Receipts", description = "Money received and what it paid (#573)")
@SecurityRequirement(name = "bearer-key")
class MemberObligationController(
    private val reads: MemberObligationQueryService,
) {
    /** What a member can pay, and what an amount would pay. */
    @GetMapping("/{member_id}/obligations")
    @Operation(
        summary = "Read what a member can pay",
        description =
            "Returns everything a payment of the member can go to, with what is due, and, with " +
                "`amount`, what a receipt of that much without a `split` would pay and hold " +
                "now. It records nothing, and the receipt decides again. Requires " +
                "`receipt.record` in some branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What the member can pay"),
        ApiResponse(responseCode = "400", description = "The amount is not a decimal"),
        ApiResponse(responseCode = "404", description = "No member has this id"),
        ApiResponse(
            responseCode = "409",
            description = "The member has left, or the society has no business date",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount is zero or does not fit the currency",
        ),
    )
    fun get(
        @PathVariable("member_id") memberId: UUID,
        @Parameter(description = "What the member pays, a decimal such as `1000.00`.")
        @RequestParam(required = false)
        amount: String?,
    ): MemberObligationsResponse =
        reads
            .obligations(
                PaymentCaller.tenant(),
                memberId,
                amount?.let { paymentQueryAmount("amount", it) },
            ).toResponse()
}
