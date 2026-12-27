package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.RecordShareContributionRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareMovementResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.RecordShareContributionCommand
import com.finaxis.platform.shares.application.account.ShareMovementService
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
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal

/** Takes a member's payment for shares (#555, ADR 0064 W1). */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_CONTRIBUTIONS, version = ApiPaths.VERSION)
@Tag(name = "Share contributions", description = "Members' payments for shares (#555)")
@SecurityRequirement(name = "bearer-key")
class ShareContributionController(
    private val movements: ShareMovementService,
) {
    /** Records a payment, opening the member's account on their first. */
    @PostMapping
    @PreAuthorize("hasAuthority('${SharePermissions.MOVEMENT_POST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Record a payment for shares",
        description =
            "Posts the payment and adds it to the member's account of the product, opened in " +
                "their home branch on the first payment. A receipt number pays into an account " +
                "once: a repeat with the same amount answers the first movement. Requires " +
                "`share_movement.post`, in a session on the account's branch. The payment needs " +
                "no second person.",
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
            description = "The payment is recorded, or was before",
            content = [Content(schema = Schema(implementation = ShareMovementResponse::class))],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The member or their branch is not the caller's to act on",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No member or product has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The member is leaving or has left, the product has no terms in force, the " +
                    "account is closed, or the receipt number was used for another amount or for " +
                    "a payment since reversed, or the society takes payments through receipts " +
                    "only (`shares.pay_through_receipt`)",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount is not admissible, or passes the ownership cap",
        ),
    )
    fun record(
        @RequestBody @Valid request: RecordShareContributionRequest,
    ): ResponseEntity<ShareMovementResponse> {
        val recorded =
            movements.contribute(
                RecordShareContributionCommand(
                    actor = ShareCaller.tenant(),
                    memberId = checkNotNull(request.memberId),
                    shareProductId = checkNotNull(request.shareProductId),
                    amount = BigDecimal(checkNotNull(request.amount)),
                    receiptNumber = checkNotNull(request.receiptNumber),
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(
            recorded.movement.toResponse(recorded.currencyCode),
        )
    }
}
