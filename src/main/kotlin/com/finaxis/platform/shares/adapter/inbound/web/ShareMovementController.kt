package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareReversalMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareReversalReasonRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.shares.application.account.ShareReversalService
import com.finaxis.platform.shares.domain.SharePermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** What a person may do to a share movement: ask for its reversal (#554, ADR 0064 S19). */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_MOVEMENTS, version = ApiPaths.VERSION)
@Tag(name = "Share reversals", description = "Correcting a share movement (#554)")
@SecurityRequirement(name = "bearer-key")
class ShareMovementController(
    private val reversals: ShareReversalService,
) {
    /** Reverses a movement, or asks a second person to when the tenant wants one. */
    @PostMapping("/{share_movement_id}/reversals")
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_REVERSE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reverse a share movement",
        description =
            "Answers PENDING while the setting `require_maker_checker_for_share_reversals` is " +
                "on (the default), or reverses the contribution at once and answers APPROVED " +
                "while it is off. The answer carries no typed reason. Requires " +
                "`share_movement.reverse` and `journal.reverse`, in a session on the account's " +
                "branch.",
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
        ApiResponse(
            responseCode = "201",
            description = "The movement is reversed (APPROVED) or the request waits (PENDING)",
            content = [
                Content(
                    schema = Schema(implementation = ShareReversalMutationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The caller posted the movement, or it is not theirs to see",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No movement has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The movement is already reversed, a request already waits, the account is " +
                    "closed, or it no longer holds the shares",
        ),
        ApiResponse(responseCode = "422", description = "The movement is not a contribution"),
    )
    fun reverse(
        @PathVariable("share_movement_id") movementId: UUID,
        @RequestBody @Valid request: ShareReversalReasonRequest,
    ): ResponseEntity<ShareReversalMutationResponse> {
        val reversal = reversals.request(ShareCaller.tenant(), movementId, request.reason)
        return ResponseEntity.status(HttpStatus.CREATED).body(reversal.toMutationResponse())
    }
}
