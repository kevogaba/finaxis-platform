package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutAccountDetailsResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutAccountResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutReasonRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.ProposePayoutAccountRequest
import com.finaxis.platform.payments.adapter.inbound.web.dto.toAccount
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.withoutTypedText
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountQueryService
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountService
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
import org.springframework.http.CacheControl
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
 * Where a member is paid by bank or mobile money (#572, ADR 0067 M4). The reads carry no
 * `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.MEMBERS, version = ApiPaths.VERSION)
@Tag(name = "Payout accounts", description = "Where members are paid (#572)")
@SecurityRequirement(name = "bearer-key")
class MemberPayoutAccountController(
    private val reads: MemberPayoutAccountQueryService,
    private val accounts: MemberPayoutAccountService,
) {
    /** Lists a member's payout accounts. */
    @GetMapping("/{member_id}/payout-accounts")
    @Operation(
        summary = "List a member's payout accounts",
        description =
            "Lists the accounts the member is or was paid on and the proposals, newest " +
                "first, each number masked. Requires `payout.view` at the member's home " +
                "branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Payout account page"),
        ApiResponse(responseCode = "400", description = "The page or size is not valid"),
        ApiResponse(
            responseCode = "404",
            description = "No admitted member has this id; only a tenant-wide caller is told so",
        ),
    )
    fun list(
        @PathVariable("member_id") memberId: UUID,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<PayoutAccountResponse> {
        val result = reads.ofMember(PaymentCaller.tenant(), memberId, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Opens a proposal. */
    @GetMapping("/{member_id}/payout-accounts/{payout_account_id}/details")
    @Operation(
        summary = "Read a proposed payout account in full",
        description =
            "Returns the whole proposal, so that whoever decides can compare it with the " +
                "member's papers. Only a PENDING one is opened, and each opening is audited. " +
                "Requires `member_payout_account.approve` at the member's home branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The proposal"),
        ApiResponse(
            responseCode = "404",
            description = "No such account of the member; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
    )
    fun details(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("payout_account_id") accountId: UUID,
    ): ResponseEntity<PayoutAccountDetailsResponse> =
        ResponseEntity
            .ok()
            .cacheControl(CacheControl.noStore())
            .body(reads.proposal(PaymentCaller.tenant(), memberId, accountId).toResponse())

    /** Proposes an account. */
    @PostMapping("/{member_id}/payout-accounts")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Propose where a member is paid",
        description =
            "Proposes a bank or mobile-money account. A second person approves it, and until " +
                "then the account in use stays. Requires `member_payout_account.propose` at " +
                "the member's home branch.",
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
            description = "Account proposed (PENDING)",
            content = [Content(schema = Schema(implementation = PayoutAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No admitted member has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "A proposal of this channel already waits, or the member has left",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The name, the account or a code is not admissible",
        ),
    )
    fun propose(
        @PathVariable("member_id") memberId: UUID,
        @RequestBody @Valid request: ProposePayoutAccountRequest,
    ): ResponseEntity<PayoutAccountResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(
                accounts
                    .propose(PaymentCaller.tenant(), request.toAccount(memberId))
                    .toResponse()
                    .withoutTypedText(),
            )

    /** Approves a proposal. */
    @PostMapping("/{member_id}/payout-accounts/{payout_account_id}/approve")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_ACCOUNT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Approve where a member is paid",
        description =
            "Approves a PENDING proposal, which ends the account of the same channel. The " +
                "proposer may not, unless the tenant switched " +
                "`require_maker_checker_for_member_payout_accounts` off. Requires " +
                "`member_payout_account.approve` at the member's home branch.",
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
            description = "The account, now in use",
            content = [Content(schema = Schema(implementation = PayoutAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account of the member; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
    )
    fun approve(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("payout_account_id") accountId: UUID,
    ): PayoutAccountResponse =
        accounts
            .approve(PaymentCaller.tenant(), memberId, accountId)
            .toResponse()
            .withoutTypedText()

    /** Rejects a proposal. */
    @PostMapping("/{member_id}/payout-accounts/{payout_account_id}/reject")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_ACCOUNT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Reject where a member is paid",
        description =
            "Rejects a PENDING proposal with a reason of 1 to 500 characters. The proposer " +
                "may not. Requires `member_payout_account.approve` at the member's home " +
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
            description = "The rejected proposal",
            content = [Content(schema = Schema(implementation = PayoutAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account of the member; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
        ApiResponse(
            responseCode = "422",
            description = "The reason is missing or longer than 500 characters",
        ),
    )
    fun reject(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("payout_account_id") accountId: UUID,
        @RequestBody @Valid request: PayoutReasonRequest,
    ): PayoutAccountResponse =
        accounts
            .reject(PaymentCaller.tenant(), memberId, accountId, request.reason)
            .toResponse()
            .withoutTypedText()

    /** Withdraws a proposal. */
    @PostMapping("/{member_id}/payout-accounts/{payout_account_id}/withdraw")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Withdraw a proposed payout account",
        description =
            "Takes a PENDING proposal back; only its proposer may. Requires " +
                "`member_payout_account.propose` at the member's home branch.",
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
            description = "The withdrawn proposal",
            content = [Content(schema = Schema(implementation = PayoutAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account of the member; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is not PENDING"),
    )
    fun withdraw(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("payout_account_id") accountId: UUID,
    ): PayoutAccountResponse =
        accounts
            .withdraw(PaymentCaller.tenant(), memberId, accountId)
            .toResponse()
            .withoutTypedText()

    /** Ends an account. */
    @PostMapping("/{member_id}/payout-accounts/{payout_account_id}/end")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_ACCOUNT_APPROVE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Stop using a payout account",
        description =
            "Ends an APPROVED account at once. A payout already approved still goes there. " +
                "Requires `member_payout_account.approve` at the member's home branch.",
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
            description = "The ended account",
            content = [Content(schema = Schema(implementation = PayoutAccountResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No such account of the member; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "The account is not APPROVED"),
    )
    fun end(
        @PathVariable("member_id") memberId: UUID,
        @PathVariable("payout_account_id") accountId: UUID,
    ): PayoutAccountResponse =
        accounts
            .end(PaymentCaller.tenant(), memberId, accountId)
            .toResponse()
            .withoutTypedText()
}
