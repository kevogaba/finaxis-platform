package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptReversalResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiptSlipResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.RecordReceiptRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.receipt.ReceiptFilter
import com.finaxis.platform.payments.application.receipt.ReceiptQueryService
import com.finaxis.platform.payments.application.receipt.ReceiptReversalService
import com.finaxis.platform.payments.application.receipt.ReceiptService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.ReceiptChannel
import com.finaxis.platform.payments.domain.ReceiptStatus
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
 * Money the society received (#573, ADR 0067 M5 to M7). The reads carry no `@PreAuthorize`: the
 * target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.RECEIPTS, version = ApiPaths.VERSION)
@Tag(name = "Receipts", description = "Money received and what it paid (#573)")
@SecurityRequirement(name = "bearer-key")
class ReceiptController(
    private val reads: ReceiptQueryService,
    private val receipts: ReceiptService,
    private val reversals: ReceiptReversalService,
) {
    /** Lists receipts, latest first. */
    @GetMapping
    @Operation(
        summary = "List receipts",
        description =
            "Lists receipts, latest first, by status, channel, member, employer, settlement " +
                "account, branch, business date (`from` and `to`, inclusive) and whole receipt " +
                "number when given. Requires `receipt.view`; a branch-scoped caller sees those " +
                "of their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Receipt page"),
        ApiResponse(
            responseCode = "400",
            description = "A page, size, date or filter is not valid",
        ),
    )
    @Suppress("LongParameterList") // Spring binds each query parameter to an argument.
    fun list(
        @RequestParam(required = false) status: ReceiptStatus?,
        @RequestParam(required = false) channel: ReceiptChannel?,
        @RequestParam("member_id", required = false) memberId: UUID?,
        @RequestParam("employer_id", required = false) employerId: UUID?,
        @RequestParam("settlement_account_id", required = false) settlementAccountId: UUID?,
        @RequestParam("branch_id", required = false) branchId: UUID?,
        @Parameter(description = "The first business date, `dd-MM-yyyy`.")
        @RequestParam(required = false)
        from: String?,
        @Parameter(description = "The last business date, `dd-MM-yyyy`.")
        @RequestParam(required = false)
        to: String?,
        @Parameter(description = "A whole receipt number, such as `R00000042`; any case.")
        @RequestParam("receipt_number", required = false)
        number: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<ReceiptResponse> {
        val filter =
            ReceiptFilter(
                status = status,
                channel = channel,
                memberId = memberId,
                employerId = employerId,
                settlementAccountId = settlementAccountId,
                branchId = branchId,
                from = from?.let { paymentQueryDate("from", it) },
                to = to?.let { paymentQueryDate("to", it) },
                number = number?.let { paymentQueryNumber(it) },
            )
        val result = reads.receipts(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one receipt. */
    @GetMapping("/{receipt_id}")
    @Operation(
        summary = "Read a receipt",
        description =
            "Returns one receipt, what it paid and what the payer typed. Requires " +
                "`receipt.view` at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The receipt"),
        ApiResponse(
            responseCode = "404",
            description =
                "No receipt has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("receipt_id") receiptId: UUID,
    ): ReceiptDetailsResponse = reads.receipt(PaymentCaller.tenant(), receiptId).toResponse()

    /** What to print for the member. */
    @GetMapping("/{receipt_id}/slip")
    @Operation(
        summary = "Read a receipt slip",
        description =
            "Returns what the slip of a receipt prints: the society, the branch, the till, the " +
                "member's number and what was paid. It holds no name. Requires `receipt.view` " +
                "at its branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The slip"),
        ApiResponse(
            responseCode = "404",
            description = "No receipt has this id; only a tenant-wide caller is told so",
        ),
    )
    fun slip(
        @PathVariable("receipt_id") receiptId: UUID,
    ): ReceiptSlipResponse = reads.slip(PaymentCaller.tenant(), receiptId).toResponse()

    /** Records money that arrived. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_RECORD}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Record a receipt",
        description =
            "Records money that arrived on an approved bank account or mobile-money " +
                "float, and applies it: as `split` states, or in the order of the by-laws " +
                "when it is omitted. What nothing takes is held for the member. Without " +
                "`member_id` the money waits in suspense (`/suspense-items`). A repeat of a " +
                "reference on the same account with the same facts answers with the first " +
                "receipt. Requires `receipt.record` at the branch of the account; money for " +
                "another branch also needs `journal.post_inter_branch`.",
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
                "The settlement account or the member is not known; only a tenant-wide " +
                    "caller is told so of the account",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account is not in use, the day is not open, the reference was " +
                    "recorded with other facts, the member has left, or a product cannot take " +
                    "its stated part",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "An amount, date, reference or part is not valid, or the parts do not add " +
                    "up",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun record(
        @RequestBody @Valid request: RecordReceiptRequest,
    ): ReceiptDetailsResponse =
        receipts.record(PaymentCaller.tenant(), request.toCommand()).toResponse()

    /** Asks for a receipt to be undone. */
    @PostMapping("/{receipt_id}/reversals")
    @PreAuthorize("hasAuthority('${PaymentPermissions.RECEIPT_REVERSAL_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Ask for a receipt to be undone",
        description =
            "Asks, with a reason of 1 to 500 characters, for a receipt to be undone with " +
                "everything it paid. A receipt that a statement proves is not undone. " +
                "Requires `receipt.request_reversal` at its branch.",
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
            description = "The pending request",
            content = [Content(schema = Schema(implementation = ReceiptReversalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description =
                "No receipt has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The receipt is not allocated, a statement proves it, or a request " +
                    "already waits",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    @ResponseStatus(HttpStatus.CREATED)
    fun requestReversal(
        @PathVariable("receipt_id") receiptId: UUID,
        @RequestBody @Valid request: ReceiptReasonRequest,
    ): ReceiptReversalResponse =
        reversals
            .request(PaymentCaller.tenant(), receiptId, request.reason)
            .toResponse()
            .withoutTypedText()
}
