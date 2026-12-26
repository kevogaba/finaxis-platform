package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiKeysetPage
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareBuildupArrearsResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.query.ShareBuildupQuery
import com.finaxis.platform.shares.application.query.ShareBuildupQueryService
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
 * Members behind with their compulsory shares (#560, ADR 0064 S8). The read carries no
 * `@PreAuthorize`: the target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_BUILDUP_ARREARS, version = ApiPaths.VERSION)
@Tag(name = "Share build-up", description = "Members behind with their shares (#560)")
@SecurityRequirement(name = "bearer-key")
class ShareBuildupController(
    private val buildup: ShareBuildupQueryService,
) {
    /** Lists the members who are behind on the business date. */
    @GetMapping
    @Operation(
        summary = "List members behind with their shares",
        description =
            "Lists admitted members who have paid less than is due by now, worked out from the " +
                "by-laws, the pack and the balances of the moment. A page may hold fewer than " +
                "`size`, or none, and still have a next one: read on until `next_cursor` is " +
                "null. Requires `share_account.view`; a branch-scoped caller sees the members " +
                "of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Members behind, by member id"),
        ApiResponse(responseCode = "400", description = "The size is out of range"),
    )
    fun overdue(
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) cursor: UUID?,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiKeysetPage<ShareBuildupArrearsResponse> {
        val page = buildup.overdue(ShareCaller.tenant(), ShareBuildupQuery(branchId, cursor, size))
        return ApiKeysetPage(
            items = page.items.map { it.toResponse(checkNotNull(page.currencyCode)) },
            nextCursor = page.next?.toString(),
            pageSize = size,
        )
    }
}
