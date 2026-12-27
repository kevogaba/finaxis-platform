package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.CashReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ReceiveTreasuryTransferRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.RequestTreasuryTransferRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SendTreasuryTransferRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.TreasuryTransferResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toArrival
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toTransfer
import com.finaxis.platform.payments.application.treasury.TreasuryQueryService
import com.finaxis.platform.payments.application.treasury.TreasuryTransferFilter
import com.finaxis.platform.payments.application.treasury.TreasuryTransferMoving
import com.finaxis.platform.payments.application.treasury.TreasuryTransferService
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
 * Money moving between a vault, a bank account and a mobile-money float (#576, ADR 0067 M10). The
 * reads carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only
 * gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.TREASURY_TRANSFERS, version = ApiPaths.VERSION)
@Tag(name = "Treasury transfers", description = "Money between vaults, banks and floats (#576)")
@SecurityRequirement(name = "bearer-key")
class TreasuryTransferController(
    private val reads: TreasuryQueryService,
    private val transfers: TreasuryTransferService,
    private val moving: TreasuryTransferMoving,
) {
    /** Lists transfers, latest first. */
    @GetMapping
    @Operation(
        summary = "List treasury transfers",
        description =
            "Lists transfers, latest first. `status=SENT` with `expected_before` lists what " +
                "is overdue. Requires `till.view`; a branch-scoped caller sees those with an " +
                "end in their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Treasury transfer page"),
        ApiResponse(responseCode = "400", description = "A filter, the page or size is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: CashTransferStatus?,
        @Parameter(description = "Only those expected before this day, as dd-MM-yyyy.")
        @RequestParam(name = "expected_before", required = false) expectedBefore: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<TreasuryTransferResponse> {
        val filter =
            TreasuryTransferFilter(
                status = status,
                expectedBefore = expectedBefore?.let { paymentQueryDate("expected_before", it) },
            )
        val result = reads.transfers(PaymentCaller.tenant(), filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one transfer. */
    @GetMapping("/{treasury_transfer_id}")
    @Operation(
        summary = "Read a treasury transfer",
        description =
            "Returns one transfer. Requires `till.view` at the branch of either end.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The transfer"),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("treasury_transfer_id") transferId: UUID,
    ): TreasuryTransferResponse = reads.transfer(PaymentCaller.tenant(), transferId).toResponse()

    /** Asks to move money. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Ask to move money",
        description =
            "Asks to move money between a vault, a bank account and a float, at least one " +
                "end being an account. Both ends must keep money on its way in one ledger " +
                "account. Requires `cash_transfer.request` at the branch the money leaves.",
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
            description = "Transfer asked for (PENDING)",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No vault or account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The day is not open, or the mapping sets do not map TRANSIT to one account",
        ),
        ApiResponse(
            responseCode = "422",
            description = "An end is not usable, or a value is not admissible",
        ),
    )
    fun request(
        @RequestBody @Valid request: RequestTreasuryTransferRequest,
    ): ResponseEntity<TreasuryTransferResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(transfers.request(PaymentCaller.tenant(), request.toTransfer()).toResponse())

    /** Approves a transfer. */
    @PostMapping("/{treasury_transfer_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a treasury transfer",
        description =
            "Approves a PENDING transfer within the authority limit of the caller. The " +
                "requester may not, unless the tenant switched " +
                "`require_maker_checker_for_cash_transfers` off. Requires " +
                "`cash_transfer.approve` at the branch the money leaves.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The transfer is not PENDING, or the mapping sets no longer agree",
        ),
        ApiResponse(
            responseCode = "422",
            description = "An end is no longer usable",
        ),
    )
    fun approve(
        @PathVariable("treasury_transfer_id") transferId: UUID,
    ): TreasuryTransferResponse = transfers.approve(PaymentCaller.tenant(), transferId).toResponse()

    /** Rejects a transfer. */
    @PostMapping("/{treasury_transfer_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a treasury transfer",
        description =
            "Rejects a PENDING transfer with a reason of 1 to 500 characters. The requester " +
                "may not. Requires `cash_transfer.approve` at the branch the money leaves.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The transfer is not PENDING",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("treasury_transfer_id") transferId: UUID,
        @RequestBody @Valid request: CashReasonRequest,
    ): TreasuryTransferResponse =
        transfers.reject(PaymentCaller.tenant(), transferId, request.reason).toResponse()

    /** Withdraws a transfer. */
    @PostMapping("/{treasury_transfer_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a treasury transfer",
        description =
            "Withdraws a PENDING transfer. Only the requester may. Requires " +
                "`cash_transfer.request` at the branch the money leaves.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The transfer is not PENDING",
        ),
    )
    fun withdraw(
        @PathVariable("treasury_transfer_id") transferId: UUID,
    ): TreasuryTransferResponse =
        transfers.withdraw(PaymentCaller.tenant(), transferId).toResponse()

    /** Sends an approved transfer. */
    @PostMapping("/{treasury_transfer_id}/send")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Send a treasury transfer",
        description =
            "Records that an APPROVED transfer left, and books it in transit. From a vault, " +
                "only the person who holds it today may, and the cash leaves it. Requires " +
                "`cash_transfer.request` at the branch the money leaves.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The transfer is not APPROVED, the vault is not held or holds less, or the " +
                    "day is not open",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reference is not admissible",
        ),
    )
    fun send(
        @PathVariable("treasury_transfer_id") transferId: UUID,
        @RequestBody(required = false) @Valid request: SendTreasuryTransferRequest?,
    ): TreasuryTransferResponse =
        moving
            .send(PaymentCaller.tenant(), transferId, request?.externalReference)
            .toResponse()

    /** Takes a transfer in. */
    @PostMapping("/{treasury_transfer_id}/receive")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_REQUEST}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Receive a treasury transfer",
        description =
            "Records that a SENT transfer arrived. Into a vault, the person who holds it " +
                "states what was counted; into an account, the caller names the line of its " +
                "statement that shows the amount. Requires `cash_transfer.request` at the " +
                "branch it goes to.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The transfer is not SENT, the count differs, no unexplained line shows it, " +
                    "the vault is not held, or the day is not open",
        ),
    )
    fun receive(
        @PathVariable("treasury_transfer_id") transferId: UUID,
        @RequestBody @Valid request: ReceiveTreasuryTransferRequest,
    ): TreasuryTransferResponse =
        moving.receive(PaymentCaller.tenant(), transferId, request.toArrival()).toResponse()

    /** Calls a transfer off. */
    @PostMapping("/{treasury_transfer_id}/cancel")
    @PreAuthorize("hasAuthority('${PaymentPermissions.TRANSFER_APPROVE}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Cancel a treasury transfer",
        description =
            "Calls an APPROVED or SENT transfer off with a reason of 1 to 500 characters. " +
                "One that was sent goes back where it left, by another person than the one who " +
                "sent it; a vault must be held today to take it. Requires " +
                "`cash_transfer.approve` at the branch the money left.",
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
            description = "The transfer",
            content = [
                Content(schema = Schema(implementation = TreasuryTransferResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No transfer has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The transfer is neither APPROVED nor SENT, the vault is not held, or the " +
                    "day is not open",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun cancel(
        @PathVariable("treasury_transfer_id") transferId: UUID,
        @RequestBody @Valid request: CashReasonRequest,
    ): TreasuryTransferResponse =
        moving.cancel(PaymentCaller.tenant(), transferId, request.reason).toResponse()
}
