package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendPayoutRouteRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.DividendPayoutRouteResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareAccountResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareMovementResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.ShareAccountFilter
import com.finaxis.platform.shares.application.dividend.DividendRouteService
import com.finaxis.platform.shares.application.query.ShareAccountQueryService
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.SharePermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Members' share accounts and what moved them (#554, ADR 0064). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Share accounts", description = "Members' share accounts and movements (#554)")
@SecurityRequirement(name = "bearer-key")
class ShareAccountController(
    private val accounts: ShareAccountQueryService,
    private val routes: DividendRouteService,
) {
    /** Lists share accounts by account number. */
    @GetMapping
    @Operation(
        summary = "List share accounts",
        description =
            "Lists share accounts by number, for one member, product, branch or status when " +
                "given. Requires `share_account.view`; a branch-scoped caller sees the accounts " +
                "of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share account page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    @Suppress("LongParameterList") // One parameter per query parameter of the route.
    fun list(
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("share_product_id", required = false) shareProductId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(required = false) status: ShareAccountStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareAccountResponse> {
        val filter = ShareAccountFilter(memberId, shareProductId, branchId, status)
        val result = accounts.list(ShareCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one share account. */
    @GetMapping("/{share_account_id}")
    @Operation(
        summary = "Read a share account",
        description =
            "Returns one account with its paid amount and whole shares. Requires " +
                "`share_account.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The share account"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("share_account_id") accountId: UUID,
    ): ShareAccountResponse = accounts.get(ShareCaller.tenant(), accountId).toResponse()

    /** Records where the account's dividends go. */
    @PutMapping("/{share_account_id}/dividend-payout-route")
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_POST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Choose where an account's dividends go",
        description =
            "Records the member's choice, used from the next payout on. A null `route` goes back " +
                "to the by-laws' default. Money sent by a route that cannot be used yet stays " +
                "payable to the member. Requires `share_movement.post` at the account's branch.",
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
        ApiResponse(responseCode = "200", description = "The route that is now set"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The share account is closed"),
    )
    fun dividendPayoutRoute(
        @PathVariable("share_account_id") accountId: UUID,
        @RequestBody request: DividendPayoutRouteRequest,
    ): DividendPayoutRouteResponse =
        routes
            .choose(ShareCaller.tenant(), accountId, request.route)
            .let { DividendPayoutRouteResponse(it.id, it.dividendPayoutRoute) }

    /** Lists what moved one account, newest first. */
    @GetMapping("/{share_account_id}/movements")
    @Operation(
        summary = "List a share account's movements",
        description =
            "Lists the account's movements, newest first, each naming its journal and what " +
                "reversed it. Requires `share_account.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share movement page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
    )
    fun movements(
        @PathVariable("share_account_id") accountId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareMovementResponse> {
        val result = accounts.movements(ShareCaller.tenant(), accountId, page, size)
        val currency = result.account.currencyCode
        return apiPageOf(
            items = result.movements.items.map { it.toResponse(currency) },
            number = page,
            size = size,
            totalItems = result.movements.totalItems,
        )
    }
}
