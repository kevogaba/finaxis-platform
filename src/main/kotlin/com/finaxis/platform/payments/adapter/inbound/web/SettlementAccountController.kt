package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.ProposeSettlementAccountRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SettlementAccountReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.SettlementAccountResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.SettlementFloatResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.UpdateSettlementAccountRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toProposal
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toSettings
import com.finaxis.platform.payments.application.settlement.SettlementAccountService
import com.finaxis.platform.payments.application.treasury.TreasuryQueryService
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.SettlementAccountStatus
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
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The bank accounts, mobile-money floats and cheque-clearing accounts of the tenant (#568, ADR
 * 0067 M2). The reads carry no `@PreAuthorize`: the `@GatedRead` service methods are their only
 * gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SETTLEMENT_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Settlement accounts", description = "The accounts money moves through (#568)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SettlementAccountController(
    private val accounts: SettlementAccountService,
    private val treasury: TreasuryQueryService,
) {
    /** Lists the tenant's settlement accounts by code. */
    @GetMapping
    @Operation(
        summary = "List settlement accounts",
        description =
            "Lists the tenant's settlement accounts by code, of one status when given. Account " +
                "numbers are masked. Requires `settlement_account.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Settlement account page"),
        ApiResponse(responseCode = "400", description = "The page, size or status is not valid"),
    )
    fun list(
        @RequestParam(required = false) status: SettlementAccountStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SettlementAccountResponse> {
        val result = accounts.list(PaymentCaller.tenant(), status, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one settlement account. */
    @GetMapping("/{settlement_account_id}")
    @Operation(
        summary = "Read a settlement account",
        description =
            "Returns one settlement account of any status, its number masked. Requires " +
                "`settlement_account.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The settlement account"),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
    )
    fun get(
        @PathVariable("settlement_account_id") accountId: UUID,
    ): SettlementAccountResponse = accounts.get(PaymentCaller.tenant(), accountId).toResponse()

    /** Reads what an account holds against its limits. */
    @GetMapping("/{settlement_account_id}/float")
    @Operation(
        summary = "Read a settlement account's float",
        description =
            "Returns the balance of the account in the books at the end of the business date, " +
                "and whether it is BELOW, WITHIN or ABOVE its limits. Requires " +
                "`settlement_account.view`.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What the account holds"),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
    )
    fun float(
        @PathVariable("settlement_account_id") accountId: UUID,
    ): SettlementFloatResponse = treasury.float(PaymentCaller.tenant(), accountId).toResponse()

    /** Proposes a settlement account, which waits as PENDING for a second person. */
    @PostMapping
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose a settlement account",
        description =
            "Proposes an account of an active branch. Its GL account is the one the approved " +
                "mapping set maps the role SETTLEMENT to, in the functional currency and used by " +
                "no other settlement account. Requires `settlement_account.propose`.",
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
            description = "Settlement account proposed (PENDING)",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No mapping set has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The code or the GL account is taken, or the mapping set is not approved",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The branch is not active, the set maps no settlement account or one in another " +
                    "currency, a file profile is not usable, or a value is not admissible",
        ),
    )
    fun propose(
        @RequestBody @Valid request: ProposeSettlementAccountRequest,
    ): ResponseEntity<SettlementAccountResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(accounts.propose(PaymentCaller.tenant(), request.toProposal()).toResponse())

    /** Replaces the settings of an approved account. */
    @PutMapping("/{settlement_account_id}/settings")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Edit a settlement account's settings",
        description =
            "Replaces the name, file profiles, statement expectation and float limits of an " +
                "APPROVED account. Where its money is booked never changes. Requires " +
                "`settlement_account.propose`.",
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
            description = "The settlement account",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The account is not APPROVED, or changed since it was read",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "A file profile is not usable, or a value is not admissible",
        ),
    )
    fun updateSettings(
        @PathVariable("settlement_account_id") accountId: UUID,
        @RequestBody @Valid request: UpdateSettlementAccountRequest,
    ): SettlementAccountResponse =
        accounts
            .updateSettings(
                PaymentCaller.tenant(),
                accountId,
                checkNotNull(request.rowVersion),
                request.toSettings(),
            ).toResponse()

    /** Approves an account another person proposed. */
    @PostMapping("/{settlement_account_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve a settlement account",
        description =
            "Approves a PENDING account once its branch, mapping set and file profiles are " +
                "checked again. The proposer may not, unless the tenant switched " +
                "`require_maker_checker_for_settlement_accounts` off. Requires " +
                "`settlement_account.approve`.",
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
            description = "The settlement account",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The account is not PENDING, or its mapping set is retired",
        ),
        ApiResponse(
            responseCode = "422",
            description =
                "The branch is no longer active, or a file profile is no longer usable",
        ),
    )
    fun approve(
        @PathVariable("settlement_account_id") accountId: UUID,
    ): SettlementAccountResponse = accounts.approve(PaymentCaller.tenant(), accountId).toResponse()

    /** Rejects an account another person proposed. */
    @PostMapping("/{settlement_account_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject a settlement account",
        description =
            "Rejects a PENDING account with a reason of 1 to 500 characters. The proposer may " +
                "not. Requires `settlement_account.approve`.",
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
            description = "The settlement account",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description =
                "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("settlement_account_id") accountId: UUID,
        @RequestBody @Valid request: SettlementAccountReasonRequest,
    ): SettlementAccountResponse =
        accounts.reject(PaymentCaller.tenant(), accountId, request.reason).toResponse()

    /** Withdraws an account the caller proposed. */
    @PostMapping("/{settlement_account_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a settlement account",
        description =
            "Withdraws a PENDING account. Only the proposer may. Requires " +
                "`settlement_account.propose`.",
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
            description = "The settlement account",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
    )
    fun withdraw(
        @PathVariable("settlement_account_id") accountId: UUID,
    ): SettlementAccountResponse = accounts.withdraw(PaymentCaller.tenant(), accountId).toResponse()

    /** Closes an approved account. */
    @PostMapping("/{settlement_account_id}/close")
    @PreAuthorize("hasAuthority('${PaymentPermissions.SETTLEMENT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Close a settlement account",
        description =
            "Closes an APPROVED account for good. Its GL account may then stand behind another " +
                "one, and its code is never used again. Requires `settlement_account.approve`.",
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
            description = "The settlement account",
            content = [Content(schema = Schema(implementation = SettlementAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No settlement account has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The account is not APPROVED"),
    )
    fun close(
        @PathVariable("settlement_account_id") accountId: UUID,
    ): SettlementAccountResponse = accounts.close(PaymentCaller.tenant(), accountId).toResponse()
}
