package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.apiPageOf
import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PayWithdrawalNoticeRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsWithdrawalResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.account.DepositWithdrawalService
import com.finaxis.platform.deposits.application.account.WithdrawalFilter
import com.finaxis.platform.deposits.application.query.WithdrawalQueryService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.deposits.domain.WithdrawalStatus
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
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Withdrawals of savings, and what becomes of the notices of them (#595, ADR 0068 N8). The reads
 * carry no `@PreAuthorize`: the target-aware `@GatedRead` service methods are their only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_WITHDRAWALS, version = ApiPaths.VERSION)
@Tag(name = "Savings withdrawals", description = "Members' savings paid out (#595)")
@SecurityRequirement(name = "bearer-key")
@Validated
class WithdrawalNoticeController(
    private val reads: WithdrawalQueryService,
    private val withdrawals: DepositWithdrawalService,
) {
    /** Lists withdrawals, newest first. */
    @GetMapping
    @Operation(
        summary = "List savings withdrawals",
        description =
            "Lists withdrawals and notices newest first, of one account or in one status when " +
                "given. Requires `savings.view`; a branch-scoped caller sees their branches.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "Withdrawal page"),
        ApiResponse(responseCode = "400", description = "The page or size is out of range"),
    )
    fun list(
        @RequestParam("savings_account_id", required = false) accountId: UUID?,
        @RequestParam(required = false) status: WithdrawalStatus?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "25") size: Int,
    ): ApiPage<SavingsWithdrawalResponse> {
        val filter = WithdrawalFilter(accountId, status)
        val result = reads.list(DepositCaller.tenant(), SavingsPolicy, filter, page, size)
        return apiPageOf(
            items = result.items.map { it.toResponse() },
            number = page,
            size = size,
            totalItems = result.totalItems,
        )
    }

    /** Reads one withdrawal or notice. */
    @GetMapping("/{savings_withdrawal_id}")
    @Operation(
        summary = "Read a savings withdrawal",
        description =
            "Returns one withdrawal or notice. Requires `savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The withdrawal"),
        ApiResponse(
            responseCode = "404",
            description = "No withdrawal has this id; only a tenant-wide caller is told so",
        ),
    )
    fun get(
        @PathVariable("savings_withdrawal_id") withdrawalId: UUID,
    ): SavingsWithdrawalResponse =
        reads.get(DepositCaller.tenant(), SavingsPolicy, withdrawalId).toResponse()

    /** Pays a withdrawal that was announced. */
    @PostMapping("/{savings_withdrawal_id}/pay")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_WITHDRAW}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay an announced withdrawal",
        description =
            "Pays the amount the notice states, once, from its `available_on` on; everything " +
                "else is as for a withdrawal without notice. Requires `savings.withdraw` at the " +
                "account's branch, with that branch selected.",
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
            description = "The money left the account, and its payout waits",
            content = [Content(schema = Schema(implementation = SavingsWithdrawalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No withdrawal has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "It is no notice that waits, its days are not over, or the account or the " +
                    "member does not allow the withdrawal now",
        ),
        ApiResponse(responseCode = "422", description = "Too few signatories signed"),
    )
    fun pay(
        @PathVariable("savings_withdrawal_id") withdrawalId: UUID,
        @RequestBody @Valid request: PayWithdrawalNoticeRequest,
    ): SavingsWithdrawalResponse =
        withdrawals
            .payNotice(DepositCaller.tenant(), SavingsPolicy, withdrawalId, request.toCommand())
            .toResponse()

    /** Takes a notice back unused. */
    @PostMapping("/{savings_withdrawal_id}/cancel")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_WITHDRAW}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Cancel a notice of a withdrawal",
        description =
            "Takes the notice back for the member. Requires `savings.withdraw` at the account's " +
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
            description = "The cancelled notice",
            content = [Content(schema = Schema(implementation = SavingsWithdrawalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No withdrawal has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(responseCode = "409", description = "It is no notice that waits"),
    )
    fun cancel(
        @PathVariable("savings_withdrawal_id") withdrawalId: UUID,
    ): SavingsWithdrawalResponse =
        withdrawals.cancelNotice(DepositCaller.tenant(), SavingsPolicy, withdrawalId).toResponse()
}
