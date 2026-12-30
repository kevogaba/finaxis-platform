package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.lending.domain.LoanParts
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What of an old loan is overdue. Its string form holds no amount. */
data class OverduePart(
    val principal: BigDecimal,
    val interest: BigDecimal,
    /**
     * When the oldest instalment that is not fully paid was due; null when nothing is overdue. All
     * that is overdue counts from it.
     */
    val since: LocalDate?,
) {
    /** All of it. */
    val total: BigDecimal get() = principal + interest

    override fun toString(): String = "OverduePart(since=$since)"
}

/** What is left of an old loan's agreed instalments. */
data class RemainingInstalments(
    val count: Int,
    /** When the first of them is due; null exactly when none is left. */
    val nextDueOn: LocalDate?,
)

/**
 * A loan that already ran when the society moved to Finaxis, on the opening date (#618, ADR 0069
 * N17). Its string form holds no amount.
 */
data class OldLoan(
    val memberId: UUID,
    val loanProductId: UUID,
    /** Its number in the old books, which it keeps. */
    val number: String,
    val disbursedOn: LocalDate,
    val originalPrincipal: BigDecimal,
    /** The interest is what it earned up to and with the opening date. */
    val owed: LoanParts,
    val overdue: OverduePart,
    /** In percent a year; it need not be the product's. */
    val annualRate: BigDecimal,
    val remaining: RemainingInstalments,
    val timesRestructured: Int,
    /** What of the member's own deposits secures it. */
    val pledged: BigDecimal,
) {
    /** Whether the line takes the loan out of the detail. */
    internal val removes: Boolean get() = owed.principal.signum() == 0

    override fun toString(): String = "OldLoan(memberId=$memberId)"
}

/** An old loan ready to store, in the member's home branch. */
data class NewLoanOpeningLine(
    val loan: OldLoan,
    val branchId: UUID,
)

/** A stored line, and whether its loan was opened. */
data class StatedLoanOpening(
    /** The id of the line, and of the loan it becomes. */
    val id: UUID,
    val loan: OldLoan,
    val branchId: UUID,
    val productCode: String,
    val currencyCode: String,
    val opened: Boolean,
)

/** What the loans of a batch come to in one branch and currency. */
data class LoanOpeningTotal(
    val branchId: UUID,
    val currencyCode: String,
    val loans: Long,
    val principal: BigDecimal,
    val accruedInterest: BigDecimal,
    /** How many of the loans owed interest. */
    val owingInterest: Long,
    /** The charges and penalties, which no control account holds. */
    val fees: BigDecimal,
) {
    override fun toString(): String = "LoanOpeningTotal(branchId=$branchId, loans=$loans)"
}

/** The charges and penalties of the loans of one product in one branch. */
data class OpeningFees(
    val branchId: UUID,
    val loanProductId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "OpeningFees(branchId=$branchId)"
}
