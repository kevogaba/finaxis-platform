package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ChequeResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ChoosePayoutChannelRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ConfirmPayoutRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.DrawChequeRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.FailPayoutRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.cheque.IssuedChequeService
import com.finaxis.platform.payments.application.payout.PayoutApprovalService
import com.finaxis.platform.payments.application.payout.PayoutFilter
import com.finaxis.platform.payments.application.payout.PayoutQueryService
import com.finaxis.platform.payments.application.payout.PayoutService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutStatus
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Money on its way to members (#572, ADR 0067 M4). A product raises a payout; nobody creates one
 * here. The reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are
 * their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.PAYOUTS, version = ApiPaths.VERSION)
@Tag(name = "Payouts", description = "Money on its way to members (#572)")
@SecurityRequirement(name = "bearer-key")
class PayoutController(
    private val reads: PayoutQueryService,
    private val payouts: PayoutService,
    private val approvals: PayoutApprovalService,
    private val cheques: IssuedChequeService,
) {
    /** Lists payouts, latest first. */
    @GetMapping
    @Operation(
        summary = "List payouts",
        description =
            "Lists payouts, latest first, by status, channel, member, batch, branch and whole " +
                "payout number when given. Requires `payout.view`; a branch-scoped caller sees " +
                "those of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Payout page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun list(
        @RequestParam(required = false) status: PayoutStatus?,
        @RequestParam(required = false) channel: PayoutChannel?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("payout_batch_id", required = false) batchId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @Parameter(description = "A whole payout number, such as `P00000042`; any case.")
        @RequestParam("payout_number", required = false)
        number: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PayoutResponse> {
        val result =
            reads.payouts(
                PaymentCaller.tenant(),
                PayoutFilter(
                    status,
                    channel,
                    memberId,
                    batchId,
                    branchId,
                    number?.let { paymentQueryNumber(it) },
                ),
                page,
                size,
            )
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one payout. */
    @GetMapping("/{payout_id}")
    @Operation(
        summary = "Read a payout",
        description =
            "Returns one payout. Requires `payout.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The payout"),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("payout_id") payoutId: UUID,
    ): PayoutResponse = reads.payout(PaymentCaller.tenant(), payoutId).toResponse()

    /** Changes how a payout is paid. */
    @PostMapping("/{payout_id}/channel")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Choose how a payout is paid",
        description =
            "Changes the channel of a PENDING payout that is in no batch. Requires " +
                "`payout.prepare` at its branch.",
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
            content = [Content(schema = Schema(implementation = PayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The payout is not PENDING, is in a batch, changed since it was read, or is for " +
                    "something never paid that way, such as a loan in cash",
        ),
    )
    fun chooseChannel(
        @PathVariable("payout_id") payoutId: UUID,
        @RequestBody @Valid request: ChoosePayoutChannelRequest,
    ): PayoutResponse =
        payouts
            .chooseChannel(
                PaymentCaller.tenant(),
                payoutId,
                checkNotNull(request.channel),
                checkNotNull(request.rowVersion),
            ).toResponse()
            .withoutTypedText()

    /** Approves a cash payout. */
    @PostMapping("/{payout_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a payout in cash or by cheque",
        description =
            "Approves a PENDING payout in cash, which a teller may then pay, or by " +
                "cheque, which is then drawn; a payout to a bank or a phone is approved with its " +
                "batch. Another person than the one who released the money approves, unless the " +
                "tenant switched `require_maker_checker_for_payout_batches` off. Savings in cash " +
                "(`teller_decides`) are not approved here: a teller pays them within their own " +
                "limit. Requires `payout.approve` at its branch.",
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
            description = "The approved payout",
            content = [
                Content(schema = Schema(implementation = PayoutResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The payout is not a PENDING one in cash or by cheque, or the teller decides",
        ),
    )
    fun approve(
        @PathVariable("payout_id") payoutId: UUID,
    ): PayoutResponse = approvals.approve(PaymentCaller.tenant(), payoutId).toResponse()

    /** Calls a payout off. */
    @PostMapping("/{payout_id}/cancel")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Cancel a payout",
        description =
            "Calls a PENDING payout, or an APPROVED one in cash, that is in no batch off, " +
                "with a reason of 1 to 500 characters; its product owes the money again. " +
                "The accounting reversal also " +
                "requires `journal.reverse` and refuses the person who released the money. " +
                "Requires `payout.approve` at its branch.",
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
            description = "The cancelled payout",
            content = [Content(schema = Schema(implementation = PayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The payout was paid or called off, or is in a batch",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun cancel(
        @PathVariable("payout_id") payoutId: UUID,
        @RequestBody @Valid request: PayoutReasonRequest,
    ): PayoutResponse =
        payouts
            .cancel(PaymentCaller.tenant(), payoutId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Draws the cheque of a payout. */
    @PostMapping("/{payout_id}/cheque")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Draw the cheque of a payout",
        description =
            "Records the cheque drawn for an approved payout by cheque. The money leaves the " +
                "bank account in the books at once. Requires `payout.prepare` at the branch of " +
                "the payout and of the account; when they differ, also " +
                "`journal.post_inter_branch`.",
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
            description = "The cheque",
            content = [Content(schema = Schema(implementation = ChequeResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "The payout or the account is not known; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The payout is not an approved one by cheque, the account is not in use, its " +
                    "cheque of this number was drawn before, or the day is not open",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The account is not a bank account, or the number is not valid",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun drawCheque(
        @PathVariable("payout_id") payoutId: UUID,
        @RequestBody @Valid request: DrawChequeRequest,
    ): ChequeResponse =
        cheques
            .draw(
                PaymentCaller.tenant(),
                payoutId,
                checkNotNull(request.settlementAccountId),
                checkNotNull(request.chequeNumber),
            ).toResponse()

    /** Records that a payout arrived. */
    @PostMapping("/{payout_id}/confirm")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Confirm a payout",
        description =
            "Records that an ISSUED payout of an exported batch reached the member. The " +
                "batch is SETTLED with its last payout. Requires `payout.prepare` at its " +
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
            responseCode = "200",
            description = "The confirmed payout",
            content = [Content(schema = Schema(implementation = PayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The payout is not ISSUED, or its file was not made",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reference is blank or longer than 100 characters",
        ),
    )
    fun confirm(
        @PathVariable("payout_id") payoutId: UUID,
        @RequestBody @Valid request: ConfirmPayoutRequest,
    ): PayoutResponse =
        payouts
            .confirm(PaymentCaller.tenant(), payoutId, request.externalReference)
            .toResponse()
            .withoutTypedText()

    /** Records that a payout did not arrive. */
    @PostMapping("/{payout_id}/fail")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Fail a payout",
        description =
            "Records why an ISSUED payout did not reach the member. What its issue posted is " +
                "reversed and its product owes the money again, once. The reversal also " +
                "requires `journal.reverse`, and `journal.post_inter_branch` across " +
                "branches, and refuses the approver of the batch. Requires `payout.prepare` " +
                "at the payout's branch.",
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
            description = "The failed payout",
            content = [Content(schema = Schema(implementation = PayoutResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The payout is not ISSUED"),
    )
    fun fail(
        @PathVariable("payout_id") payoutId: UUID,
        @RequestBody @Valid request: FailPayoutRequest,
    ): PayoutResponse =
        payouts
            .fail(PaymentCaller.tenant(), payoutId, checkNotNull(request.failureCode))
            .toResponse()
            .withoutTypedText()
}
