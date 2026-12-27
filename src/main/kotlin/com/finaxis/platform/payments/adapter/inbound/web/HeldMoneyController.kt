package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ApplyHeldMoneyRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.HeldMoneyResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayHeldMoneyBackRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.receipt.HeldMoneyService
import com.finaxis.platform.payments.application.receipt.ReceiptQueryService
import com.finaxis.platform.payments.application.receipt.ReceiptService
import com.finaxis.platform.payments.domain.PaymentPermissions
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Money the society holds for a member (#573, ADR 0067 M6): what is held, what of it pays what
 * they owe, and what is paid back. The read carries no `@PreAuthorize`: the target-aware
 * `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Held money", description = "Money held for a member (#573)")
@SecurityRequirement(name = "bearer-key")
class HeldMoneyController(
    private val reads: ReceiptQueryService,
    private val receipts: ReceiptService,
    private val held: HeldMoneyService,
) {
    /** What is held for a member. */
    @GetMapping("/{member_id}/held-money")
    @Operation(
        summary = "Read what is held for a member",
        description =
            "Returns what the society holds for a member, one entry for each branch whose books " +
                "hold some, so at most one per branch; empty for a member nobody holds money " +
                "for. Requires `receipt.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(ApiResponse(responseCode = "200", description = "What is held"))
    fun get(
        @PathVariable("member_id") memberId: UUID,
    ): HeldMoneyResponse = reads.heldFor(PaymentCaller.tenant(), memberId).toResponse()

    /** Applies held money to what the member owes. */
    @PostMapping("/{member_id}/held-money/applications")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_RECORD}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Apply money held for a member",
        description =
            "Applies money held in one branch to what the member owes, as `split` states " +
                "or in the order of the by-laws, and records it as an INTERNAL receipt. All " +
                "of the amount must have something to pay. A repeat of a reference with the " +
                "same facts answers with the first receipt. Requires `receipt.record` at the " +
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
            description = "The receipt and what it paid",
            content = [Content(schema = Schema(implementation = ReceiptDetailsResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The branch or the member is not known",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Less is held than asked, the member owes less, the day is not open, or " +
                    "the reference was used with other facts",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "An amount, reference or part is not valid",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun apply(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ApplyHeldMoneyRequest,
    ): ReceiptDetailsResponse =
        receipts.applyHeld(PaymentCaller.tenant(), request.toCommand(memberId)).toResponse()

    /** Pays held money back. */
    @PostMapping("/{member_id}/held-money/payouts")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay held money back to a member",
        description =
            "Asks for a payout of money held in one branch; it is batched and approved " +
                "like any other. A repeat of a reference with the same facts answers with the " +
                "first payout. Requires `payout.prepare` at the branch.",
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
            description = "The payout",
            content = [Content(schema = Schema(implementation = PayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The branch or the member is not known",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "Less is held than asked, the day is not open, or the reference was used " +
                    "for another payout",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "An amount or reference is not valid",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun payBack(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: PayHeldMoneyBackRequest,
    ): PayoutResponse =
        held.payBack(PaymentCaller.tenant(), request.toCommand(memberId)).toResponse()
}
