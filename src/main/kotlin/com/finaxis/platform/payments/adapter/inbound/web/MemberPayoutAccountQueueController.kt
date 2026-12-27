package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutAccountResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountQueryService
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The payout accounts of every member, for who decides on them (#572). The `@GatedRead` service
 * method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBER_PAYOUT_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Payout accounts", description = "Where members are paid (#572)")
@SecurityRequirement(name = "bearer-key")
class MemberPayoutAccountQueueController(
    private val reads: MemberPayoutAccountQueryService,
) {
    /** Lists the tenant's payout accounts. */
    @GetMapping
    @Operation(
        summary = "List the tenant's payout accounts",
        description =
            "Lists payout accounts, newest first, of one status when given: PENDING lists " +
                "what waits for a decision. Each number is masked. Requires `payout.view` " +
                "tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Payout account page"),
        ApiResponse(responseCode = "400", description = "The page, size or status is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: MemberPayoutAccountStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PayoutAccountResponse> {
        val result = reads.ofTenant(PaymentCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
