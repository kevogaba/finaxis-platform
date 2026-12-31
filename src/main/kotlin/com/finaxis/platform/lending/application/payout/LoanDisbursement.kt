package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LoanDisbursementStatus
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What one payout of a loan came to. */
data class DisbursedAmounts(
    /** What it added to the principal. */
    val gross: BigDecimal,
    /** The charges held back or added. */
    val charges: BigDecimal,
    /** What cleared an earlier loan. */
    val cleared: BigDecimal,
) {
    /** What the member gets. */
    val net: BigDecimal get() = gross - charges - cleared

    override fun toString(): String = "DisbursedAmounts([redacted])"
}

/** The way a payout went. */
data class PayoutRoute(
    val channel: LoanPayoutChannel,
    /** The savings account it went into. */
    val depositAccountId: UUID?,
    /** The payout that carries it otherwise. */
    val payoutId: UUID?,
)

/** One payout of a loan (`loan_disbursement`). */
data class LoanDisbursement(
    val id: UUID,
    val organisationId: UUID,
    val loanId: UUID,
    /** Its number among the payouts of the loan. */
    val tranche: Int,
    val amounts: DisbursedAmounts,
    /** Null when nothing was left for the member. */
    val route: PayoutRoute?,
    val authorisedBy: UUID,
    val status: LoanDisbursementStatus,
    val returnedOn: LocalDate?,
    val createdAt: Instant,
)

/** A payout to record; its postings already carry [id]. */
data class NewLoanDisbursement(
    val id: UUID,
    val amounts: DisbursedAmounts,
    /** Null when nothing was left for the member. */
    val route: PayoutRoute?,
    val authorisedBy: UUID,
)

/** Stores payouts of loans, always within one tenant. A writer holds the loan's balance. */
interface LoanDisbursementStore {
    /** Appends a payout of [loan], numbered after those it has. */
    fun insert(
        loan: LoanAccount,
        new: NewLoanDisbursement,
    ): LoanDisbursement

    /** One payout, or null when the tenant has none of [id]. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanDisbursement?

    /** The payouts of [loan] that were not returned, the first one first. */
    fun standing(loan: LoanAccount): List<LoanDisbursement>

    /** Marks [disbursement] as returned on [today]; it fails when it already was. */
    fun markReturned(
        disbursement: LoanDisbursement,
        today: LocalDate,
        actorId: UUID,
    )

    /** A page of the payouts of [loan], the newest first. */
    fun list(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanDisbursement>
}
