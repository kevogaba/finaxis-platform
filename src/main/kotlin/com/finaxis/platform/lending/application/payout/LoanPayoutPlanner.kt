package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.isOverdue
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.applications.LoanAppraiser
import com.finaxis.platform.lending.application.applications.LoanDecisionChecks
import com.finaxis.platform.lending.application.applications.LoanSubmissionChecks
import com.finaxis.platform.lending.application.applications.QuotedApplication
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanDrawdown
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.isAmount
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/** A payout that may go ahead. */
class PlannedPayout(
    val version: LoanProductVersion,
    /** The principal of the whole loan, when all of it is paid out. */
    val approvedPrincipal: BigDecimal,
    /** What is paid out now, and of how much. */
    val share: DrawnShare,
    /** The schedule the loan runs on after it. */
    val schedule: List<LoanInstalment>,
    /** The earlier loan that it pays off; null when it pays none off. */
    val replaced: LoanToClear?,
) {
    /** What is paid out now. */
    val drawdown: LoanDrawdown get() = share.drawdown
}

/** What is paid out now of a loan. */
class DrawnShare(
    val drawdown: LoanDrawdown,
    /** What was left of the approved amount before it. */
    val available: BigDecimal,
    /** Whether less than that may be paid out. */
    val inParts: Boolean,
)

/**
 * Works out what is paid out now and requires that it may be (ADR 0069 N4, N5, N13). The member's
 * standing is asked again each time, and the law's own rules before the first payout.
 */
@Component
class LoanPayoutPlanner(
    private val submissions: LoanSubmissionChecks,
    private val quotes: LoanApplicationQuotes,
    private val appraiser: LoanAppraiser,
    private val decisions: LoanDecisionChecks,
    private val loans: LoanAccountStore,
    private val disbursements: LoanDisbursementStore,
) {
    /**
     * What paying [asked], or all that is left, of [held] comes to; [loan] is null at first, and
     * [replaced] is the loan that it pays off.
     */
    fun plan(
        held: HeldPayout,
        loan: LoanAccount?,
        asked: BigDecimal?,
        replaced: LoanToClear?,
    ): PlannedPayout {
        submissions.requireEligible(held.standing)
        val application = held.application
        if (application.kind.reschedules) {
            conflict(
                LoanPayoutErrors.WRONG_KIND,
                "The application gives a running loan another schedule and pays nothing out.",
            )
        }
        if (loan != null && loan.status != LoanStatus.ACTIVE) {
            conflict(LoanAccountErrors.NOT_ACTIVE, "The loan is closed or cancelled.")
        }
        val quoted = quotes.of(application, application.amount, held.today)
        if (loan == null) {
            decisions.requireLawful(appraiser.appraise(application, quoted, held.today))
        }
        val share = shareOf(quoted, loan, asked, replaced)
        val drawdown = share.drawdown
        return PlannedPayout(
            version = quoted.version,
            approvedPrincipal = quoted.quote.principal,
            share = share,
            schedule =
                if (loan == null) {
                    LoanSchedules.first(
                        quoted.version.terms,
                        quoted.quote,
                        drawdown.gross,
                        application.currencyCode,
                    ) ?: refuse("The amount is too small for so many instalments.")
                } else {
                    scheduleAfter(quoted.version, loan, drawdown, held.today)
                },
            replaced = replaced,
        )
    }

    /** The charges are the product's, on the approved amount, taken once by the first payout. */
    private fun shareOf(
        quoted: QuotedApplication,
        loan: LoanAccount?,
        asked: BigDecimal?,
        replaced: LoanToClear?,
    ): DrawnShare {
        val quote = quoted.quote
        val standing = loan?.let(disbursements::standing).orEmpty()
        val charged = standing.any { it.amounts.charges.signum() > 0 }
        val drawn =
            standing.sumOf { it.amounts.gross } -
                if (charged) quote.capitalised else BigDecimal.ZERO
        val left = quote.request.amount - drawn
        if (left.signum() <= 0) {
            conflict(
                LoanPayoutErrors.FULLY_PAID_OUT,
                "Nothing of the approved amount is left to pay out.",
            )
        }
        val currency = quoted.version.currencyCode
        val amount = LoanAmounts.atMinorUnit(requireAmount(asked ?: left, left, currency), currency)
        val inParts = quoted.version.terms.tranchesAllowed && replaced == null
        if (amount < left && !inParts) {
            invalid(
                LoanPayoutErrors.TRANCHES_NOT_ALLOWED,
                "The product, or a loan that pays an earlier one off, is paid out at once.",
                AMOUNT,
            )
        }
        val charges =
            quote.charges
                .filter { it.charge.timing.fromLoan && it.amount.signum() > 0 }
                .takeUnless { charged }
                .orEmpty()
        val drawdown = LoanDrawdown(amount, charges, replaced?.total ?: BigDecimal.ZERO)
        requireEnough(drawdown, replaced != null)
        return DrawnShare(drawdown, left, inParts)
    }

    /** Nothing may be left for the member only where the earlier loan took all of it. */
    private fun requireEnough(
        drawdown: LoanDrawdown,
        replaces: Boolean,
    ) {
        if (replaces && drawdown.net.signum() < 0) {
            conflict(
                LoanPayoutErrors.REFINANCE_TOO_LOW,
                "The loan is too small for its charges and what clears the earlier one today.",
            )
        }
        if (!replaces && drawdown.net.signum() <= 0) {
            refuse("The payout has to be more than the charges held back from it.")
        }
    }

    private fun requireAmount(
        amount: BigDecimal,
        left: BigDecimal,
        currencyCode: String,
    ): BigDecimal {
        if (!isAmount(amount, currencyCode) || amount > left) {
            refuse("The amount is not above zero or is more than is left of the approved one.")
        }
        return amount
    }

    private fun scheduleAfter(
        version: LoanProductVersion,
        loan: LoanAccount,
        drawdown: LoanDrawdown,
        today: LocalDate,
    ): List<LoanInstalment> {
        val running = loans.runningSchedule(loan)
        if (loan.isOverdue(running, today)) {
            conflict(
                LoanPayoutErrors.INSTALMENT_OVERDUE,
                "Something of the loan is due and not paid.",
            )
        }
        if (running.none { it.dueOn > today }) {
            conflict(
                LoanPayoutErrors.NO_INSTALMENT_LEFT,
                "The loan has no instalment left to repay more with.",
            )
        }
        return LoanSchedules.rest(
            version.terms,
            running,
            RunningDebt(
                principal = loan.position.owed.principal + drawdown.gross,
                accrued = loan.position.owed.interest,
                currencyCode = loan.currencyCode,
            ),
            today,
        ) ?: refuse("The amount is too small for so many instalments.")
    }

    private fun refuse(detail: String): Nothing =
        invalid(LoanPayoutErrors.AMOUNT_INVALID, detail, AMOUNT)

    private companion object {
        const val AMOUNT = "amount"
    }
}
