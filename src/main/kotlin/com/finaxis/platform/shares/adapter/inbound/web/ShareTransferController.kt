package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.shares.adapter.inbound.web.dto.ApproveShareTransferRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.RejectShareTransferRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.RequestShareTransferRequest
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareTransferMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.ShareTransferResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toMutationResponse
import com.finaxis.platform.shares.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.shares.application.account.CommitteeMinute
import com.finaxis.platform.shares.application.account.RequestShareTransferCommand
import com.finaxis.platform.shares.application.account.ShareTransferService
import com.finaxis.platform.shares.application.query.ShareAccountQueryService
import com.finaxis.platform.shares.application.query.ShareRequestQuery
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRequestStatus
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
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

/**
 * Transfers of shares between members (#556, ADR 0064 S20). The reads carry no `@PreAuthorize`: the
 * target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SHARE_TRANSFERS, version = ApiPaths.VERSION)
@Tag(name = "Share transfers", description = "Shares given to another member (#556)")
@SecurityRequirement(name = "bearer-key")
class ShareTransferController(
    private val reads: ShareAccountQueryService,
    private val transfers: ShareTransferService,
) {
    /** Lists transfers, newest first. */
    @GetMapping
    @Operation(
        summary = "List share transfers",
        description =
            "Lists transfers, newest first; `status=PENDING` is what awaits a decision. " +
                "Requires `share_account.view`; a branch-scoped caller sees the transfers out of " +
                "their branches' accounts.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Share transfer page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam(required = false) status: ShareRequestStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ShareTransferResponse> {
        val query = ShareRequestQuery(status, page, size)
        val result = reads.transfers(ShareCaller.tenant(), query)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one transfer. */
    @GetMapping("/{share_transfer_id}")
    @Operation(
        summary = "Read a share transfer",
        description =
            "Returns one transfer and its decision. Requires `share_account.view` at the branch " +
                "of the account the shares leave.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The share transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("share_transfer_id") transferId: UUID,
    ): ShareTransferResponse = reads.transfer(ShareCaller.tenant(), transferId).toResponse()

    /** Asks to transfer shares. */
    @PostMapping
    @PreAuthorize("hasAuthority('${SharePermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Ask to transfer shares",
        description =
            "Records a request; no share moves until it is approved. The shares may be meant for " +
                "an applicant, who then has to be admitted first. The regulatory pack decides " +
                "whether shares may be transferred and how long they are held first; the member " +
                "keeps the required shares unless they are leaving. Requires " +
                "`share_transfer.request` at the account's branch. " +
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
        ApiResponse(
            responseCode = "201",
            description = "The transfer awaits a decision",
            content = [
                Content(
                    schema = Schema(implementation = ShareTransferMutationResponse::class),
                ),
            ],
        ),
        ApiResponse(
            responseCode = "403",
            description = "The account's branch is not the caller's to act on",
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The shares cannot be transferred: the pack or the product's terms do not allow " +
                    "it, the member owes the society, holds too little or for too short, or the " +
                    "person to receive them is not active",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The amount is not admissible or takes the receiver past the ownership cap, or " +
                    "the receiver is unknown or is the giver",
        ),
    )
    fun request(
        @RequestBody @Valid request: RequestShareTransferRequest,
    ): ResponseEntity<ShareTransferMutationResponse> {
        val pending =
            transfers.request(
                RequestShareTransferCommand(
                    actor = ShareCaller.tenant(),
                    fromAccountId = checkNotNull(request.fromAccountId),
                    toMemberId = checkNotNull(request.toMemberId),
                    amount = BigDecimal(checkNotNull(request.amount)),
                    reason = request.reason,
                ),
            )
        return ResponseEntity.status(HttpStatus.CREATED).body(pending.toMutationResponse())
    }

    /** Approves a transfer and moves the shares. */
    @PostMapping("/{share_transfer_id}/approve")
    @PreAuthorize("hasAuthority('${SharePermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve a share transfer",
        description =
            "Moves the shares, opening the receiver's account if they have none, and records the " +
                "committee's minute. The person who asked may approve only while the setting " +
                "`require_maker_checker_for_share_transfers` is off. " +
                "Every rule is checked again. " +
                "Requires `share_transfer.approve`, in a session on the giver's branch; accounts " +
                "of two branches also need `journal.post_inter_branch`. " +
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
        ApiResponse(responseCode = "200", description = "The shares have moved"),
        ApiResponse(responseCode = "403", description = "The caller asked for the transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The transfer is not pending, a rule no longer lets it happen, or the person to " +
                    "receive the shares is not yet an active member",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The minute's reference or date is not admissible, or the receiver would pass " +
                    "the ownership cap",
        ),
    )
    fun approve(
        @PathVariable("share_transfer_id") transferId: UUID,
        @RequestBody @Valid request: ApproveShareTransferRequest,
    ): ShareTransferMutationResponse {
        val minute =
            CommitteeMinute(
                reference = checkNotNull(request.committeeMinuteReference),
                metOn = checkNotNull(request.committeeMetOn),
            )
        return transfers.approve(ShareCaller.tenant(), transferId, minute).toMutationResponse()
    }

    /** Refuses a transfer, with a reason. */
    @PostMapping("/{share_transfer_id}/reject")
    @PreAuthorize("hasAuthority('${SharePermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reject a share transfer",
        description =
            "Refuses the request; no share moves. Never the person who asked. Requires " +
                "`share_transfer.approve` at the account's branch. " +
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
        ApiResponse(responseCode = "200", description = "The transfer is rejected"),
        ApiResponse(responseCode = "403", description = "The caller asked for the transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The transfer is not pending"),
    )
    fun reject(
        @PathVariable("share_transfer_id") transferId: UUID,
        @RequestBody @Valid request: RejectShareTransferRequest,
    ): ShareTransferMutationResponse =
        transfers.reject(ShareCaller.tenant(), transferId, request.reason).toMutationResponse()

    /** Withdraws one's own request. */
    @PostMapping("/{share_transfer_id}/withdraw")
    @PreAuthorize("hasAuthority('${SharePermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw a share transfer",
        description =
            "Gives the request up; only the person who asked may. Requires " +
                "`share_transfer.request` at the account's branch. " +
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
        ApiResponse(responseCode = "200", description = "The transfer is withdrawn"),
        ApiResponse(responseCode = "403", description = "The caller did not ask for the transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The transfer is not pending"),
    )
    fun withdraw(
        @PathVariable("share_transfer_id") transferId: UUID,
    ): ShareTransferMutationResponse =
        transfers.withdraw(ShareCaller.tenant(), transferId).toMutationResponse()
}
