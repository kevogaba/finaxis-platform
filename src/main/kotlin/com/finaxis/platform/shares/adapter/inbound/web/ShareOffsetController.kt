package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.RejectShareOffsetRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareOffsetMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareOffsetResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.ShareOffsetService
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
 * Offsets of shares against a loan (#558, ADR 0064 S5): their reads, and a refusal or a
 * withdrawal. The lending module asks and approves through `ShareOffsets`. The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_OFFSETS, version = ApiPaths.VERSION)
@Tag(name = "Share offsets", description = "Shares that pay a member's loan (#558)")
@SecurityRequirement(name = "bearer-key")
class ShareOffsetController(
    private val reads: ShareAccountQueryService,
    private val offsets: ShareOffsetService,
) {
    /** Lists offsets, newest first. */
    @GetMapping
    @Operation(
        summary = "List share offsets",
        description =
            "Lists offsets, newest first; `status=PENDING` is what awaits a decision. " +
                "Requires `share_account.view`; a branch-scoped caller sees those of their " +
                "branches' accounts.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share offset page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: ShareRequestStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareOffsetResponse> {
        val query = ShareRequestQuery(status, page, size)
        val result = reads.offsets(ShareCaller.tenant(), query)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one offset. */
    @GetMapping("/{share_offset_id}")
    @Operation(
        summary = "Read a share offset",
        description =
            "Returns one offset and its decision. Requires `share_account.view` at the " +
                "account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The share offset"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("share_offset_id") offsetId: UUID,
    ): ShareOffsetResponse = reads.offset(ShareCaller.tenant(), offsetId).toResponse()

    /** Refuses an offset, with a reason. */
    @PostMapping("/{share_offset_id}/reject")
    @PreAuthorize("hasAuthority('${SharePermissions.OFFSET_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reject a share offset",
        description =
            "Refuses the request; no share moves. Never the person who asked. Requires " +
                "`share_offset.approve` at the account's branch. " +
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
        ApiResponse(responseCode = "200", description = "The offset is rejected"),
        ApiResponse(responseCode = "403", description = "The caller asked for the offset"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The offset is not pending"),
    )
    fun reject(
        @PathVariable("share_offset_id") offsetId: UUID,
        @RequestBody @Valid request: RejectShareOffsetRequest,
    ): ShareOffsetMutationResponse =
        offsets.reject(ShareCaller.tenant(), offsetId, request.reason).toMutationResponse()

    /** Withdraws one's own request. */
    @PostMapping("/{share_offset_id}/withdraw")
    @PreAuthorize("hasAuthority('${SharePermissions.OFFSET_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw a share offset",
        description =
            "Gives the request up; only the person who asked may. Requires " +
                "`share_offset.request` at the account's branch. " +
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
        ApiResponse(responseCode = "200", description = "The offset is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not ask for the offset"),
        ApiResponse(
            responseCode = "404",
            description = "No offset has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The offset is not pending"),
    )
    fun withdraw(
        @PathVariable("share_offset_id") offsetId: UUID,
    ): ShareOffsetMutationResponse =
        offsets.withdraw(ShareCaller.tenant(), offsetId).toMutationResponse()
}
