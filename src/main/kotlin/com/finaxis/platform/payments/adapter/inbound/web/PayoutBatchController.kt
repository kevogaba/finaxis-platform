package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutBatchResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.PreparePayoutBatchRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.payout.PayoutBatchService
import com.finaxis.platform.payments.application.payout.PayoutQueryService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBatchStatus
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
import java.util.UUID

/**
 * Files of payouts, prepared by one person and approved by another (#572, ADR 0067 M4). The
 * reads carry no `@PreAuthorize`: the `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PAYOUT_BATCHES, version = ApiPaths.VERSION)
@Tag(name = "Payout batches", description = "Files that pay members (#572)")
@SecurityRequirement(name = "bearer-key")
class PayoutBatchController(
    private val reads: PayoutQueryService,
    private val batches: PayoutBatchService,
) {
    /** Lists batches, latest first. */
    @GetMapping
    @Operation(
        summary = "List payout batches",
        description =
            "Lists batches, latest first, of one status when given. Requires `payout.view` " +
                "tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Payout batch page"),
        ApiResponse(responseCode = "400", description = "The page, size or status is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: PayoutBatchStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PayoutBatchResponse> {
        val result = reads.batches(PaymentCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one batch. */
    @GetMapping("/{payout_batch_id}")
    @Operation(
        summary = "Read a payout batch",
        description =
            "Returns one batch; its payouts are those of `GET /payouts` with its id. " +
                "Requires `payout.view` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The payout batch"),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): PayoutBatchResponse = reads.batch(PaymentCaller.tenant(), batchId).toResponse()

    /** Prepares a batch. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Prepare a payout batch",
        description =
            "Puts waiting payouts of the way the settlement account pays, whose members have " +
                "an approved account, in one batch: those stated, or the oldest 2,000. The " +
                "business day must be open and the posting rule of PAYOUT_ISSUED in force. " +
                "Requires `payout.prepare` tenant-wide.",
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
            description = "Batch prepared (PENDING)",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account is not in use or has no payout profile, the day is not open, or " +
                    "a payout cannot be paid",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The settlement account does not pay by file, or nothing can post the " +
                    "payouts",
        ),
    )
    fun prepare(
        @RequestBody @Valid request: PreparePayoutBatchRequest,
    ): ResponseEntity<PayoutBatchResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                batches
                    .prepare(
                        PaymentCaller.tenant(),
                        checkNotNull(request.settlementAccountId),
                        request.payoutIds,
                    ).toResponse(),
            )

    /** Approves a batch. */
    @PostMapping("/{payout_batch_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a payout batch",
        description =
            "Approves a PENDING batch and fixes where each member is paid. Its payouts are " +
                "posted after the answer: read them until none is APPROVED. The person who " +
                "prepared it may not, unless the tenant switched " +
                "`require_maker_checker_for_payout_batches` off. Requires `payout.approve` " +
                "tenant-wide.",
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
            responseCode = "200",
            description = "The approved batch",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The batch is not PENDING, a member lost their account, the day is not open, " +
                    "or a name does not fit the character set of the file",
        ),
        ApiResponse(responseCode = "422", description = "Nothing can post the payouts"),
    )
    fun approve(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): PayoutBatchResponse = batches.approve(PaymentCaller.tenant(), batchId).toResponse()

    /** Rejects a batch. */
    @PostMapping("/{payout_batch_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a payout batch",
        description =
            "Rejects a PENDING batch with a reason of 1 to 500 characters; its payouts wait " +
                "again. The person who prepared it may not. Requires `payout.approve` " +
                "tenant-wide.",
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
            responseCode = "200",
            description = "The rejected batch",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The batch is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("payout_batch_id") batchId: UUID,
        @RequestBody @Valid request: PayoutReasonRequest,
    ): PayoutBatchResponse =
        batches.reject(PaymentCaller.tenant(), batchId, request.reason).toResponse()

    /** Withdraws a batch. */
    @PostMapping("/{payout_batch_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a payout batch",
        description =
            "Takes a PENDING batch back; only the person who prepared it may. Its payouts " +
                "wait again. Requires `payout.prepare` tenant-wide.",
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
            responseCode = "200",
            description = "The withdrawn batch",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The batch is not PENDING"),
    )
    fun withdraw(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): PayoutBatchResponse = batches.withdraw(PaymentCaller.tenant(), batchId).toResponse()
}
