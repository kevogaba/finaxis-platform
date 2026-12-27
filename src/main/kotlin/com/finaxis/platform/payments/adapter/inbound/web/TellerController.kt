package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayCashRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.RequestTellerApprovalRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.TakeCashRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.TellerApprovalResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.teller.TellerApprovalService
import com.finaxis.platform.payments.application.teller.TellerPayoutService
import com.finaxis.platform.payments.application.teller.TellerReceiptService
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** What a teller does for members at their open session (#578, ADR 0067 M11). */
@RestController
@RequestMapping(ApiPaths.Routes.TILL_SESSIONS, version = ApiPaths.VERSION)
@Tag(name = "Tellers", description = "Cash taken from and paid to members (#578)")
@SecurityRequirement(name = "bearer-key")
class TellerController(
    private val receipts: TellerReceiptService,
    private val payouts: TellerPayoutService,
    private val approvals: TellerApprovalService,
) {
    /** Takes cash from a member. */
    @PostMapping("/{till_session_id}/receipts")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_RECORD}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Take cash from a member",
        description =
            "Takes cash at the caller's own open session and pays what it states, or " +
                "what the by-laws say comes first; the rest is held for the member. A " +
                "repeat of a reference with the same facts answers with the first " +
                "receipt. A till above its limit takes no more until cash has gone to the " +
                "vault. An amount above the caller's own limit needs an approval. " +
                "Requires `receipt.record` and `till_session.operate` at the till's " +
                "branch, and `journal.post_inter_branch` when a part belongs to another " +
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
            content = [
                Content(schema = Schema(implementation = ReceiptDetailsResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No session or member has this id; only a tenant-wide caller is told " +
                    "so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not open today, the till is above its limit, the " +
                    "approval cannot be used, the reference was recorded with other facts, or " +
                    "a part cannot be paid",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount, the reference or the split is not valid",
        ),
    )
    fun takeCash(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestBody @Valid request: TakeCashRequest,
    ): ReceiptDetailsResponse =
        receipts.record(PaymentCaller.tenant(), request.toCommand(sessionId)).toResponse()

    /** Pays a payout in cash. */
    @PostMapping("/{till_session_id}/payouts")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay a payout in cash",
        description =
            "Pays an APPROVED cash payout at the caller's own open session. It is " +
                "CONFIRMED at once and cannot be undone. A repeat at the same session " +
                "answers with the payout. An amount above the caller's own limit needs an " +
                "approval. Requires `till_session.operate` at the till's branch, " +
                "`payout.view` at the payout's, and `journal.post_inter_branch` when the " +
                "two differ.",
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
            description = "The payout",
            content = [
                Content(schema = Schema(implementation = PayoutResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No session or payout has this id; only a tenant-wide caller is told " +
                    "so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not open today, the payout is not an APPROVED one in " +
                    "cash, the till holds less, or the approval cannot be used",
        ),
    )
    fun payCash(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestBody @Valid request: PayCashRequest,
    ): PayoutResponse =
        payouts
            .pay(
                PaymentCaller.tenant(),
                sessionId,
                checkNotNull(request.payoutId),
                request.tellerApprovalId,
            ).toResponse()

    /** Asks for cash above the caller's own limit. */
    @PostMapping("/{till_session_id}/teller-approvals")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask for cash above one's own limit",
        description =
            "Asks another person to allow a receipt from a member, or a payout, above " +
                "the caller's own limit. What is allowed is good once, at the same " +
                "session, for the same member, payout and amount. Requires " +
                "`till_session.operate` at the till's branch, and `payout.view` at the " +
                "payout's.",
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
            description = "The request",
            content = [
                Content(schema = Schema(implementation = TellerApprovalResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No session, member or payout has this id; only a tenant-wide caller " +
                    "is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The session is not open today, the amount is within the limit, or the " +
                    "payout was asked for already",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A receipt names a member and an amount, a payout names the payout " +
                    "only",
        ),
    )
    fun requestApproval(
        @PathVariable("till_session_id") sessionId: UUID,
        @RequestBody @Valid request: RequestTellerApprovalRequest,
    ): TellerApprovalResponse =
        approvals.request(PaymentCaller.tenant(), sessionId, request.toCommand()).toResponse()
}
