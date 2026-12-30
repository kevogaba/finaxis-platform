package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CashReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.CashTransferResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiveCashTransferRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.RequestCashTransferRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toTransfer
import com.finaxis.platform.payments.application.till.CashTransferFilter
import com.finaxis.platform.payments.application.till.CashTransferReceiving
import com.finaxis.platform.payments.application.till.CashTransferService
import com.finaxis.platform.payments.application.till.TillQueryService
import com.finaxis.platform.payments.domain.CashTransferStatus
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
 * Cash moving between tills and the vault (#570, ADR 0067 M10). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.CASH_TRANSFERS, version = ApiPaths.VERSION)
@Tag(name = "Cash transfers", description = "Cash between tills and the vault (#570)")
@SecurityRequirement(name = "bearer-key")
class CashTransferController(
    private val reads: TillQueryService,
    private val transfers: CashTransferService,
    private val receiving: CashTransferReceiving,
) {
    /** Lists transfers, latest first. */
    @GetMapping
    @Operation(
        summary = "List cash transfers",
        description =
            "Lists transfers, latest first, of one status or one till when given. Requires " +
                "`till.view`; a branch-scoped caller sees those with an end in their " +
                "branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Cash transfer page"),
        ApiResponse(responseCode = "400", description = "The page, size or status is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: CashTransferStatus?,
        @RequestParam("till_id", required = false) tillId: UUID?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<CashTransferResponse> {
        val filter = CashTransferFilter(status, tillId)
        val result = reads.transfers(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one transfer. */
    @GetMapping("/{cash_transfer_id}")
    @Operation(
        summary = "Read a cash transfer",
        description =
            "Returns one transfer. Requires `till.view` at the branch of either end.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The cash transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("cash_transfer_id") transferId: UUID,
    ): CashTransferResponse = reads.transfer(PaymentCaller.tenant(), transferId).toResponse()

    /** Asks to move cash. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to move cash",
        description =
            "The person who holds the source till asks to move cash to another till " +
                "within its limit. A till that was counted may still send once no difference " +
                "waits. Requires `cash_transfer.request` at the branch the cash leaves.",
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
            description = "Cash transfer asked for (PENDING)",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No till has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The till holds less, nobody may send from it, or the destination would " +
                    "pass its limit",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The tills are not two tills of one currency, or a value is not " +
                    "admissible",
        ),
    )
    fun request(
        @RequestBody @Valid request: RequestCashTransferRequest,
    ): ResponseEntity<CashTransferResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(transfers.request(PaymentCaller.tenant(), request.toTransfer()).toResponse())

    /** Approves a transfer. */
    @PostMapping("/{cash_transfer_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a cash transfer",
        description =
            "Approves a PENDING transfer within the authority limit of the caller. The " +
                "requester may not, unless the tenant switched " +
                "`require_maker_checker_for_cash_transfers` off. Nothing moves until it is " +
                "received. Requires `cash_transfer.approve` at the branch the cash leaves.",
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
            description = "The cash transfer",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The transfer is not PENDING, or its tills can no longer make it",
        ),
    )
    fun approve(
        @PathVariable("cash_transfer_id") transferId: UUID,
    ): CashTransferResponse = transfers.approve(PaymentCaller.tenant(), transferId).toResponse()

    /** Rejects a transfer. */
    @PostMapping("/{cash_transfer_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a cash transfer",
        description =
            "Rejects a PENDING transfer with a reason of 1 to 500 characters. The " +
                "requester may not. Requires `cash_transfer.approve` at the branch the cash " +
                "leaves.",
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
            description = "The cash transfer",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The transfer is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("cash_transfer_id") transferId: UUID,
        @RequestBody @Valid request: CashReasonRequest,
    ): CashTransferResponse =
        transfers.reject(PaymentCaller.tenant(), transferId, request.reason).toResponse()

    /** Withdraws a transfer. */
    @PostMapping("/{cash_transfer_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a cash transfer",
        description =
            "Withdraws a PENDING transfer. Only the requester may. Requires " +
                "`cash_transfer.request` at the branch the cash leaves.",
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
            description = "The cash transfer",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The transfer is not PENDING"),
    )
    fun withdraw(
        @PathVariable("cash_transfer_id") transferId: UUID,
    ): CashTransferResponse = transfers.withdraw(PaymentCaller.tenant(), transferId).toResponse()

    /** Calls an approved transfer off. */
    @PostMapping("/{cash_transfer_id}/cancel")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel a cash transfer",
        description =
            "Calls an APPROVED transfer off before it is received, with a reason of 1 to " +
                "500 characters. Requires `cash_transfer.approve` at the branch the cash " +
                "leaves.",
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
            description = "The cash transfer",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The transfer is not APPROVED"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun cancel(
        @PathVariable("cash_transfer_id") transferId: UUID,
        @RequestBody @Valid request: CashReasonRequest,
    ): CashTransferResponse =
        transfers.cancel(PaymentCaller.tenant(), transferId, request.reason).toResponse()

    /** Takes the cash in. */
    @PostMapping("/{cash_transfer_id}/receive")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SESSION_OPERATE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Receive a cash transfer",
        description =
            "The person who holds the destination, never the one who holds the source, " +
                "confirms the counted amount. The cash then moves in both tills and in the " +
                "ledger. Requires `till_session.operate` at the branch it goes to; tills of two " +
                "branches also need `journal.post_inter_branch`.",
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
            description = "The cash transfer",
            content = [Content(schema = Schema(implementation = CashTransferResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No cash transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The transfer is not APPROVED, the count differs, a till is not held, the " +
                    "day is not open, or no payments mapping set is stated",
        ),
    )
    fun receive(
        @PathVariable("cash_transfer_id") transferId: UUID,
        @RequestBody @Valid request: ReceiveCashTransferRequest,
    ): CashTransferResponse =
        receiving
            .receive(
                PaymentCaller.tenant(),
                transferId,
                checkNotNull(request.countedAmount).toBigDecimal(),
            ).toResponse()
}
