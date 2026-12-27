package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.BounceChequeRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ChequeDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ChequeResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiveChequeRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.cheque.ChequeBouncing
import com.finaxis.platform.payments.application.cheque.ChequeFilter
import com.finaxis.platform.payments.application.cheque.ChequeQueryService
import com.finaxis.platform.payments.application.cheque.IssuedChequeService
import com.finaxis.platform.payments.application.cheque.ReceivedChequeService
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.ChequeStatus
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The cheques members pay with and those the society draws (#580, ADR 0067 M12). The reads carry
 * no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.CHEQUES, version = ApiPaths.VERSION)
@Tag(name = "Cheques", description = "Cheques received and drawn (#580)")
@SecurityRequirement(name = "bearer-key")
class ChequeController(
    private val reads: ChequeQueryService,
    private val received: ReceivedChequeService,
    private val bouncing: ChequeBouncing,
    private val issued: IssuedChequeService,
) {
    /** Lists cheques, latest first. */
    @GetMapping
    @Operation(
        summary = "List cheques",
        description =
            "Lists the cheques members paid with (`direction=IN`, requires `receipt.view`) or " +
                "those the society drew (`direction=OUT`, requires `payout.view`), latest " +
                "first, by status, bank account, member and branch when given. A " +
                "branch-scoped caller sees those of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cheque page"),
        ApiResponse(responseCode = "400", description = "A page, size or filter is not valid"),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun list(
        @RequestParam direction: ChequeDirection,
        @RequestParam(required = false) status: ChequeStatus?,
        @RequestParam("settlement_account_id", required = false) settlementAccountId: UUID?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ChequeResponse> {
        val filter = ChequeFilter(direction, status, settlementAccountId, memberId, branchId)
        val result = reads.cheques(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one cheque. */
    @GetMapping("/{cheque_id}")
    @Operation(
        summary = "Read a cheque",
        description =
            "Returns one cheque and what was typed about who drew it. Requires `receipt.view` " +
                "for a member's cheque and `payout.view` for one of the society, at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The cheque"),
        ApiResponse(
            responseCode = "404",
            description = "No cheque has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("cheque_id") chequeId: UUID,
    ): ChequeDetailsResponse = reads.cheque(PaymentCaller.tenant(), chequeId).toResponse()

    /** Records a cheque a member pays with. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_RECORD}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Record a member's cheque",
        description =
            "Records a cheque with its receipt, whose money waits in a cheque clearing account " +
                "and pays nothing until the bank has it. The bank account it is paid into is " +
                "in the same branch. A repeat of the same bank, number and member answers " +
                "with the first cheque, unless that one bounced. Requires `receipt.record` at " +
                "the branch.",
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
                "An account or the member is not known; only a tenant-wide caller is told so " +
                    "of an account",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "An account is not in use, the day is not open, the cheque was recorded with " +
                    "other facts, the member has left, or its clearing could not be posted",
        ),
        ApiResponse(
            responseCode = "422",
            description = "An account, amount, number, bank code, date or drawer is not valid",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun receive(
        @RequestBody @Valid request: ReceiveChequeRequest,
    ): ChequeResponse = received.receive(PaymentCaller.tenant(), request.toCommand()).toResponse()

    /** Clear a member's cheque. */
    @PostMapping("/{cheque_id}/clear")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_RECORD}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Clear a member's cheque",
        description =
            "Records that the bank has the money of a cheque. It moves into the bank account and " +
                "pays what the member owes, in the order of the by-laws. An imported statement " +
                "that shows the cheque's number and amount does the same. Requires " +
                "`receipt.record` at its branch.",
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
        ApiResponse(responseCode = "200", description = "The cheque"),
        ApiResponse(
            responseCode = "404",
            description = "No cheque has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The cheque cleared or bounced already, or the day is not open",
        ),
    )
    fun clear(
        @PathVariable("cheque_id") chequeId: UUID,
    ): ChequeResponse = received.clear(PaymentCaller.tenant(), chequeId).toResponse()

    /** Bounce a member's cheque. */
    @PostMapping("/{cheque_id}/bounce")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_REVERSAL_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Bounce a member's cheque",
        description =
            "Records that the bank did not honour a cheque. What was posted when it came in is " +
                "reversed, and the member owes the fee of the by-laws (`cheque_bounce_fee`), " +
                "unless the reason is `RECORDED_IN_ERROR`. Requires `receipt.approve_reversal` " +
                "at its branch; the person who recorded the cheque is refused.",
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
        ApiResponse(responseCode = "200", description = "The cheque"),
        ApiResponse(
            responseCode = "404",
            description = "No cheque has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The cheque cleared or bounced already, or the day is not open",
        ),
    )
    fun bounce(
        @PathVariable("cheque_id") chequeId: UUID,
        @RequestBody @Valid request: BounceChequeRequest,
    ): ChequeResponse =
        bouncing
            .bounce(PaymentCaller.tenant(), chequeId, checkNotNull(request.reason))
            .toResponse()

    /** Record that the bank paid a cheque. */
    @PostMapping("/{cheque_id}/present")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Record that the bank paid a cheque",
        description =
            "Records that the bank paid a cheque of the society, which confirms its payout. An " +
                "imported statement that shows its number does the same. Requires " +
                "`payout.prepare` at the branch of the payout.",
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
        ApiResponse(responseCode = "200", description = "The cheque"),
        ApiResponse(
            responseCode = "404",
            description = "No cheque has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The cheque was presented or cancelled already",
        ),
    )
    fun present(
        @PathVariable("cheque_id") chequeId: UUID,
    ): ChequeResponse = issued.present(PaymentCaller.tenant(), chequeId).toResponse()

    /** Cancel a cheque of the society. */
    @PostMapping("/{cheque_id}/cancel")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Cancel a cheque of the society",
        description =
            "Stops a cheque the bank has not paid. What was posted when it was " +
                "drawn is reversed, its payout fails and the member is owed the " +
                "money again. Tell the bank to stop it first. Requires " +
                "`payout.approve` at the branch of the payout; the person who drew " +
                "the cheque is refused.",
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
        ApiResponse(responseCode = "200", description = "The cheque"),
        ApiResponse(
            responseCode = "404",
            description = "No cheque has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The cheque was presented or cancelled already, or the day is not open",
        ),
    )
    fun cancel(
        @PathVariable("cheque_id") chequeId: UUID,
    ): ChequeResponse = issued.cancel(PaymentCaller.tenant(), chequeId).toResponse()
}
