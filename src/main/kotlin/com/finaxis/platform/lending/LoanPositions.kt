package com.finaxis.platform.lending

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a running loan owes and how late it is, as the last run or act left it. */
data class LoanStanding(
    val loanId: UUID,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val principal: BigDecimal,
    /** What was earned so far and not paid. */
    val interest: BigDecimal,
    /** Charges and penalties. */
    val charges: BigDecimal,
    /** The due date of the oldest instalment that is not paid; null when none is late. */
    val pastDueSince: LocalDate?,
    val daysPastDue: Int,
    /** How often a decision gave it another schedule (#615). */
    val timesRescheduled: Int,
) {
    override fun toString(): String = "LoanStanding(loanId=$loanId, daysPastDue=$daysPastDue)"
}

/**
 * The running loans of a society, for whoever classifies them (#614, ADR 0069 N15). It checks no
 * permission.
 */
interface LoanPositions {
    /** The loan [loanId], or null when it does not run. */
    fun of(
        organisationId: UUID,
        loanId: UUID,
    ): LoanStanding?

    /** At most [limit] of them in the order of their ids, starting after [after]. */
    fun page(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<LoanStanding>
}
