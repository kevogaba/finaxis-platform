package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.InterestRunResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.interest.InterestRunQueryService
import com.finaxis.platform.deposits.domain.SavingsPolicy
import io.swagger.v3.oas.annotations.Operation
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
 * The days the interest of a savings product was worked out for (#592, ADR 0068 N5). A job does
 * the work, so there is nothing to ask for here. The `@GatedRead` service method is the only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_PRODUCTS, version = ApiPaths.VERSION)
@Tag(name = "Savings interest", description = "The daily interest of savings products (#592)")
@SecurityRequirement(name = "bearer-key")
class SavingsInterestController(
    private val runs: InterestRunQueryService,
) {
    /** Lists the days of one product, newest first. */
    @GetMapping("/{savings_product_id}/interest-runs")
    @Operation(
        summary = "List the daily interest of a savings product",
        description =
            "Lists, newest first, each day and branch the product's interest was worked out for " +
                "and what was posted. Whole minor units are posted and the rest is carried to " +
                "the next day. `PAYMENT_DUE` waits to be added to the accounts, which needs a " +
                "withholding tax in the regulatory pack. Requires `savings_product.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Page of days"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(responseCode = "404", description = "No such product in the tenant"),
    )
    fun list(
        @PathVariable("savings_product_id") productId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<InterestRunResponse> {
        val result = runs.list(DepositCaller.tenant(), SavingsPolicy, productId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }
}
