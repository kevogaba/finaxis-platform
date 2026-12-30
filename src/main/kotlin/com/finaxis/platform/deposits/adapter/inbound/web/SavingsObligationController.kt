package com.finaxis.platform.deposits.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.adapter.inbound.web.dto.ObligationPaymentResponse
import com.finaxis.platform.deposits.adapter.inbound.web.dto.PayObligationRequest
import com.finaxis.platform.deposits.adapter.inbound.web.dto.toPaymentResponse
import com.finaxis.platform.deposits.application.account.SavingsObligationService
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Pays what members owe the society out of their savings (#597, ADR 0068 N8). */
@RestController
@RequestMapping(ApiPaths.Routes.SAVINGS_ACCOUNTS, version = ApiPaths.VERSION)
@Tag(name = "Savings accounts", description = "Members' withdrawable savings (#588)")
@SecurityRequirement(name = "bearer-key")
@Validated
class SavingsObligationController(
    private val savings: SavingsObligationService,
) {
    /** Pays what the member owes. */
    @PostMapping("/{savings_account_id}/obligation-payments")
    @PreAuthorize("hasAuthority('${DepositPermissions.SAVINGS_TRANSFER}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Pay what a member owes with their savings",
        description =
            "Pays fees, loans or shares that are due or expected this month, all together or " +
                "not at all, and is final. Requires `savings.transfer` at the account's " +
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
            description = "The money left the account and paid what is owed",
            content = [
                Content(schema = Schema(implementation = ObligationPaymentResponse::class)),
            ],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No account has this id; only a tenant-wide caller is told so",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The account or the member does not allow it now, the product does not clear " +
                    "to receipts, or a product cannot take its part",
        ),
        ApiResponse(
            responseCode = "422",
            description = "The amount does not fit, or is more than the member owes",
        ),
    )
    fun pay(
        @PathVariable("savings_account_id") accountId: UUID,
        @RequestBody @Valid request: PayObligationRequest,
    ): ResponseEntity<ObligationPaymentResponse> =
        savings
            .pay(
                DepositCaller.tenant(),
                SavingsPolicy,
                accountId,
                request.obligation,
                checkNotNull(request.amount).toBigDecimal(),
            ).let { ResponseEntity.status(HttpStatus.CREATED).body(it.toPaymentResponse()) }
}
