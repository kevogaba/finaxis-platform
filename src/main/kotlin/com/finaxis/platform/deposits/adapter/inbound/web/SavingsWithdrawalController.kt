package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.GiveWithdrawalNoticeRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.SavingsWithdrawalResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.WithdrawSavingsRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.WithdrawalOutlookResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.deposits.application.account.DepositWithdrawalService
import com.finaxis.platform.deposits.application.query.WithdrawalOutlookService
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.SavingsPolicy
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
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Pays members their savings (#595, ADR 0068 N8). Non-withdrawable deposits have no such route:
 * they are paid out only when their member leaves. The read carries no `@PreAuthorize`: the
 * target-aware `@GatedRead` service method is its only gate.
 */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Savings withdrawals", description = "Members' savings paid out (#595)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsWithdrawalController(
    private val withdrawals: DepositWithdrawalService,
    private val outlooks: WithdrawalOutlookService,
) {
    /** Tells what a withdrawal would meet, before one is made. */
    @GetMapping("/{savings_account_id}/withdrawal-outlook")
    @Operation(
        summary = "Read what a withdrawal would meet",
        description =
            "Returns the most that can be taken out now, the charge, how many withdrawals are " +
                "left this month, the by-laws' rule of notice, who signs, and the codes that any " +
                "withdrawal would be refused with. Nothing is stored or held: the withdrawal " +
                "judges it all again. Requires `savings.view` at the account's branch.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "What a withdrawal would meet"),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The tenant has no business date or no by-laws in force",
        ),
    )
    fun outlook(
        @PathVariable("savings_account_id") accountId: UUID,
    ): WithdrawalOutlookResponse =
        outlooks.of(DepositCaller.tenant(), SavingsPolicy, accountId).toResponse()

    /** Takes money out of the account and has the member paid. */
    @PostMapping("/{savings_account_id}/withdrawals")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_WITHDRAW}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Withdraw savings",
        description =
            "Takes the money out of the account and asks for its payout, together. In cash, a " +
                "teller pays it within their own limit; above it, or without one, a second " +
                "person approves at the till. Any other way it joins a payout batch. A payout " +
                "that fails puts the money back. Requires `savings.withdraw` at the account's " +
                "branch, with that branch selected.",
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
            description = "The money left the account, and its payout waits",
            content = [Content(schema = Schema(implementation = SavingsWithdrawalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account does not hold the money or pays none out now, the member may not " +
                    "take it out, the product's withdrawals of the month are used up, or the " +
                    "by-laws ask for notice",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount is not admissible, or too few signatories signed",
        ),
    )
    fun withdraw(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: WithdrawSavingsRequest,
    ): ResponseEntity<SavingsWithdrawalResponse> =
        withdrawals
            .withdraw(
                DepositCaller.tenant(),
                SavingsPolicy,
                accountId,
                request.money(),
                request.toCommand(),
            ).let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }

    /** Records that the member announced a withdrawal. */
    @PostMapping("/{savings_account_id}/withdrawal-notices")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_WITHDRAW}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Give notice of a withdrawal",
        description =
            "Records a withdrawal larger than the by-laws let pass at once " +
                "(`withdrawal_notice_above`), payable once `withdrawal_notice_days` have passed. " +
                "It holds no money. Requires `savings.withdraw` at the account's branch.",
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
            description = "The notice",
            content = [Content(schema = Schema(implementation = SavingsWithdrawalResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description = "The account is closed, or a withdrawal this small needs no notice",
        ),
        ApiResponse(responseCode = "422", description = "The amount is not admissible"),
    )
    fun giveNotice(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: GiveWithdrawalNoticeRequest,
    ): ResponseEntity<SavingsWithdrawalResponse> =
        withdrawals
            .giveNotice(DepositCaller.tenant(), SavingsPolicy, accountId, request.money())
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }
}
