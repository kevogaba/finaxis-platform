package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.adapter.inbound.web.dto.AskLoanOffsetRequest
import com.finaxis.platform.lending.adapter.inbound.web.dto.LoanOffsetResponse
import com.finaxis.platform.lending.adapter.inbound.web.dto.toCommand
import com.finaxis.platform.lending.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.lending.application.repayment.LoanOffsetService
import com.finaxis.platform.lending.domain.LendingPermissions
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

private const val NO_LOAN = "No such loan; answered only to a tenant-wide holder"

/** Loans paid from the borrower's own deposits or shares (#611, ADR 0069 N12). */
@RestController
@RequestMapping("${ApiPaths.Routes.LOANS}/{loan_id}/offsets", version = ApiPaths.VERSION)
@Tag(name = "Loan offsets", description = "Loans paid from deposits or shares (#611)")
@SecurityRequirement(name = "bearer-key")
class LoanOffsetController(
    private val offsets: LoanOffsetService,
) {
    /** Asks for one. */
    @PostMapping
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_OFFSET}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Ask to pay a loan from the borrower's own account",
        description =
            "Nothing moves until another officer approves it. It is read, rejected and " +
                "withdrawn among the offsets of deposits or shares. Requires `loan.offset` at " +
                "the loan's branch, and the code to offset that kind of account at the " +
                "account's.",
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
            description = "Asked for",
            content = [Content(schema = Schema(implementation = LoanOffsetResponse::class))],
        ),
        ApiResponse(responseCode = "404", description = NO_LOAN),
        ApiResponse(
            responseCode = "409",
            description =
                "The loan is not running, the amount is more than clears it, the account is " +
                    "not the borrower's or may not pay, or another request waits for it",
        ),
        ApiResponse(responseCode = "422", description = "Something stated is not admissible"),
    )
    fun ask(
        @PathVariable("loan_id") loanId: UUID,
        @RequestBody @Valid request: AskLoanOffsetRequest,
    ): ResponseEntity<LoanOffsetResponse> =
        offsets
            .ask(LendingCaller.tenant(), request.toCommand(loanId))
            .let { ResponseEntity.status(HttpStatus.CREATED).body(it.toResponse()) }

    /** Approves one, which pays the loan. */
    @PostMapping("/{offset_id}/approve")
    @PreAuthorize("hasAuthority('${LendingPermissions.LOAN_OFFSET}')")
    @IdempotentMutation(
        scope = IdempotencyScopeKind.TENANT,
        transaction = IdempotencyTransactionMode.SERIALIZABLE,
    )
    @Operation(
        summary = "Approve paying a loan from the borrower's own account",
        description =
            "Takes the money and pays the loan in the product's order, in one step, once the " +
                "notice the law asks for has run out. Another person than the one who asked, " +
                "unless the institution turned that off. Requires `loan.offset` at the loan's " +
                "branch, and the code to approve an offset of that kind of account at the " +
                "account's.",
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
        ApiResponse(responseCode = "200", description = "The loan is paid that much"),
        ApiResponse(responseCode = "404", description = NO_LOAN),
        ApiResponse(
            responseCode = "409",
            description =
                "No such request waits for the loan, its notice still runs, the amount is more " +
                    "than clears the loan now, the account holds too little, or its product " +
                    "does not credit the loan's own accounts",
        ),
    )
    fun approve(
        @PathVariable("loan_id") loanId: UUID,
        @PathVariable("offset_id") offsetId: UUID,
    ): LoanOffsetResponse = offsets.approve(LendingCaller.tenant(), loanId, offsetId).toResponse()
}
