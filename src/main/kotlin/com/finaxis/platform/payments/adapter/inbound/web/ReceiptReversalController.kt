package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptReversalResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.receipt.ReceiptQueryService
import com.finaxis.platform.payments.application.receipt.ReceiptReversalService
import com.finaxis.platform.payments.application.receipt.ReversalFilter
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.ReceiptReversalStatus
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
 * The requests to undo a receipt and their decision (#573, ADR 0067 M7). The list carries no
 * `@PreAuthorize`: the target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.RECEIPT_REVERSALS, version = ApiPaths.VERSION)
@Tag(name = "Receipt reversals", description = "Requests to undo a receipt (#573)")
@SecurityRequirement(name = "bearer-key")
class ReceiptReversalController(
    private val reads: ReceiptQueryService,
    private val reversals: ReceiptReversalService,
) {
    /** Lists requests, latest first. */
    @GetMapping
    @Operation(
        summary = "List requests to undo a receipt",
        description =
            "Lists requests, latest first, by status or receipt when given. Requires " +
                "`receipt.view`; a branch-scoped caller sees those of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Request page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: ReceiptReversalStatus?,
        @RequestParam("receipt_id", required = false) receiptId: UUID?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ReceiptReversalResponse> {
        val filter = ReversalFilter(status, receiptId)
        val result = reads.reversals(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Approves a request, which undoes the receipt. */
    @PostMapping("/{reversal_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_REVERSAL_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Undo a receipt",
        description =
            "Approves a request: every part and the receipt itself are reversed together, " +
                "or nothing is. Another person than the one who asked approves, unless the " +
                "tenant switched `require_maker_checker_for_receipt_reversals` off. The " +
                "accounting reversal also requires `journal.reverse` and refuses the person " +
                "who recorded the receipt. Requires `receipt.approve_reversal` at its branch.",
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
            description = "The approved request",
            content = [Content(schema = Schema(implementation = ReceiptReversalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending, the day is not open, a statement proves the " +
                    "receipt, or what it paid cannot be given back",
        ),
    )
    fun approve(
        @PathVariable("reversal_id") reversalId: UUID,
    ): ReceiptReversalResponse =
        reversals
            .approve(PaymentCaller.tenant(), reversalId)
            .toResponse()
            .withoutTypedText()

    /** Rejects a request. */
    @PostMapping("/{reversal_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_REVERSAL_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Reject a request to undo a receipt",
        description =
            "Rejects a request with a reason of 1 to 500 characters; never the person who " +
                "asked. Requires `receipt.approve_reversal` at its branch.",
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
            description = "The rejected request",
            content = [Content(schema = Schema(implementation = ReceiptReversalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("reversal_id") reversalId: UUID,
        @RequestBody @Valid request: ReceiptReasonRequest,
    ): ReceiptReversalResponse =
        reversals
            .reject(PaymentCaller.tenant(), reversalId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Takes a request back. */
    @PostMapping("/{reversal_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_REVERSAL_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw a request to undo a receipt",
        description =
            "Takes a pending request back; only the person who asked. Requires " +
                "`receipt.request_reversal` at its branch.",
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
            description = "The withdrawn request",
            content = [Content(schema = Schema(implementation = ReceiptReversalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No request has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The request is not pending",
        ),
    )
    fun withdraw(
        @PathVariable("reversal_id") reversalId: UUID,
    ): ReceiptReversalResponse =
        reversals
            .withdraw(PaymentCaller.tenant(), reversalId)
            .toResponse()
            .withoutTypedText()
}
