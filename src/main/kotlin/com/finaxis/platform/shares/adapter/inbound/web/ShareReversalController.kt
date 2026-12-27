package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareReversalMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareReversalReasonRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareReversalResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.ShareReversalService
import com.finaxis.platform.shares.application.query.ShareAccountQueryService
import com.finaxis.platform.shares.application.query.ShareRequestQuery
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRequestStatus
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Requests to reverse a share movement and their decisions (#554, ADR 0064 S19). The reads carry
 * no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_REVERSALS, version = ApiPaths.VERSION)
@Tag(name = "Share reversals", description = "Correcting a share movement (#554)")
@SecurityRequirement(name = "bearer-key")
class ShareReversalController(
    private val reads: ShareAccountQueryService,
    private val reversals: ShareReversalService,
) {
    /** Lists reversals, newest first. */
    @GetMapping
    @Operation(
        summary = "List share reversals",
        description =
            "Lists reversals, newest first; `status=PENDING` is what awaits a second person. " +
                "Requires `share_account.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share reversal page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: ShareRequestStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareReversalResponse> {
        val query = ShareRequestQuery(status, page, size)
        val result = reads.reversals(ShareCaller.tenant(), query)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one reversal. */
    @GetMapping("/{share_reversal_id}")
    @Operation(
        summary = "Read a share reversal",
        description =
            "Returns one reversal and its decision. Requires `share_account.view` at the " +
                "account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The share reversal"),
        ApiResponse(
            responseCode = "404",
            description = "No reversal has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("share_reversal_id") reversalId: UUID,
    ): ShareReversalResponse = reads.reversal(ShareCaller.tenant(), reversalId).toResponse()

    /** Approves a request and reverses the movement. */
    @PostMapping("/{share_reversal_id}/approve")
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_REVERSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a share reversal",
        description =
            "Reverses the movement. The person who asked may approve only while the setting " +
                "`require_maker_checker_for_share_reversals` is off, and never the person who " +
                "posted the movement. Requires `share_movement.reverse` and `journal.reverse`, " +
                "in a session on the account's branch. " +
                "The answer carries no typed reason; the read does.",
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
        ApiResponse(responseCode = "200", description = "The movement is reversed"),
        ApiResponse(
            responseCode = "403",
            description = "The caller asked for the reversal or posted the movement",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No reversal has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The reversal cannot be decided now"),
    )
    fun approve(
        @PathVariable("share_reversal_id") reversalId: UUID,
    ): ShareReversalMutationResponse =
        reversals.approve(ShareCaller.tenant(), reversalId).toMutationResponse()

    /** Refuses a request, with a reason. */
    @PostMapping("/{share_reversal_id}/reject")
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_REVERSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reject a share reversal",
        description =
            "Refuses the request; the movement stands. Never the person who asked. Requires " +
                "`share_movement.reverse` at the account's branch. " +
                "The answer carries no typed reason; the read does.",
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
        ApiResponse(responseCode = "200", description = "The request is rejected"),
        ApiResponse(responseCode = "403", description = "The caller asked for the reversal"),
        ApiResponse(
            responseCode = "404",
            description = "No reversal has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The reversal cannot be decided now"),
    )
    fun reject(
        @PathVariable("share_reversal_id") reversalId: UUID,
        @RequestBody @Valid request: ShareReversalReasonRequest,
    ): ShareReversalMutationResponse =
        reversals.reject(ShareCaller.tenant(), reversalId, request.reason).toMutationResponse()

    /** Withdraws one's own request. */
    @PostMapping("/{share_reversal_id}/withdraw")
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_REVERSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw a share reversal",
        description =
            "Gives the request up; only the person who asked may. Requires " +
                "`share_movement.reverse` at the account's branch. " +
                "The answer carries no typed reason; the read does.",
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
        ApiResponse(responseCode = "200", description = "The request is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not ask for the reversal"),
        ApiResponse(
            responseCode = "404",
            description = "No reversal has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The reversal cannot be decided now"),
    )
    fun withdraw(
        @PathVariable("share_reversal_id") reversalId: UUID,
    ): ShareReversalMutationResponse =
        reversals.withdraw(ShareCaller.tenant(), reversalId).toMutationResponse()
}
