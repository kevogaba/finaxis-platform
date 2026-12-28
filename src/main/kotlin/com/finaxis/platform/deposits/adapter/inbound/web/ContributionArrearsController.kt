package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ContributionArrearsResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.query.ContributionArrearsQuery
import com.finaxis.platform.deposits.application.query.ContributionArrearsQueryService
import com.finaxis.platform.deposits.domain.BosaPolicy
import io.swagger.v3.oas.annotations.Operation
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
 * Members behind with their monthly deposits (#598, ADR 0068 N4). The read carries no
 * `@PreAuthorize`: the target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.BOSA_CONTRIBUTION_ARREARS, version = ApiPaths.VERSION)
@Tag(name = "BOSA contributions", description = "Members behind with their deposits (#598)")
@SecurityRequirement(name = "bearer-key")
class ContributionArrearsController(
    private val arrears: ContributionArrearsQueryService,
) {
    /** Lists the members who are behind on the business date. */
    @GetMapping
    @Operation(
        summary = "List members behind with their monthly deposits",
        description =
            "Lists admitted members who have paid less than the months before this one asked, " +
                "worked out from what they agreed to, the by-laws and what they contributed. A " +
                "page may hold fewer than `size`, or none, and still have a next one: read on " +
                "until `next_cursor` is null. Requires `bosa_deposit.view`; a branch-scoped " +
                "caller sees the members of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Members behind, by member id"),
        ApiResponse(responseCode = "400", description = "The size is out of range"),
    )
    fun overdue(
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) cursor: UUID?,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiKeysetPage<ContributionArrearsResponse> {
        val page =
            arrears.overdue(
                DepositCaller.tenant(),
                BosaPolicy,
                ContributionArrearsQuery(branchId, cursor, size),
            )
        return ApiKeysetPage(
            items = page.items.map { it.toResponse(page.currencyCode) },
            nextCursor = page.next?.toString(),
            pageSize = size,
        )
    }
}
