package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.application.waiver.LoanWaiver
import com.finaxis.platform.lending.application.waiver.RequestWaiverCommand
import com.finaxis.platform.lending.domain.LoanWaiverKind
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import java.util.UUID

/** What somebody asks to waive of a loan. */
data class RequestLoanWaiverRequest(
    @field:NotNull
    val kind: LoanWaiverKind?,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(example = "250.00", description = "At most what is owed of that part now.")
    val amount: String?,
    @field:Schema(description = "Why, 1 to 500 characters.")
    val reason: String?,
) {
    override fun toString(): String = "RequestLoanWaiverRequest(kind=$kind)"

    internal fun toCommand(loanId: UUID) =
        RequestWaiverCommand(
            loanId = loanId,
            kind = checkNotNull(kind),
            amount = checkNotNull(amount).toBigDecimal(),
            reason = reason,
        )
}

/** A request to waive part of a loan, and what was decided. */
data class LoanWaiverResponse(
    val id: UUID,
    val loanId: UUID,
    val loanNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val kind: LoanWaiverKind,
    val amount: String,
    val currencyCode: String,
    val reason: String,
    val decision: DecisionResponse,
    @field:Schema(description = "What took it off the loan; set once it is approved.")
    val movementId: UUID?,
    val rowVersion: Long,
)

internal fun LoanWaiver.toResponse() =
    LoanWaiverResponse(
        id = id,
        loanId = loan.id,
        loanNumber = loan.loanNumber,
        memberId = loan.memberId,
        branchId = loan.branchId,
        kind = terms.kind,
        amount = terms.amount.inCurrency(loan.currencyCode),
        currencyCode = loan.currencyCode,
        reason = terms.reason,
        decision = decision.toResponse(),
        movementId = movementId,
        rowVersion = rowVersion,
    )
