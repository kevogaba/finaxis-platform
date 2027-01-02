package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanChangeChecks
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.repayment.LoanRepaymentPostings
import com.finaxis.platform.lending.application.repayment.LoanRepaymentReader
import com.finaxis.platform.lending.application.repayment.LoanRepaymentRules
import com.finaxis.platform.lending.application.repayment.RepayableLoan
import com.finaxis.platform.lending.application.repayment.RepaymentPlan
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** An earlier loan, held, with what clears it today. */
class LoanToClear(
    val of: RepayableLoan,
    val plan: RepaymentPlan,
) {
    /** Which loan it is. */
    val id: UUID get() = of.loan.id

    /** What clears it, the charge for doing so early included. */
    val total: BigDecimal get() = plan.parts.total

    /** Works it out. */
    companion object {
        /** All that clears [of] today. */
        fun of(of: RepayableLoan): LoanToClear {
            val plan = LoanRepaymentRules.planOf(of, LoanRepaymentRules.clearanceOf(of).total)
            return LoanToClear(of, checkNotNull(plan) { "What clears a loan does not clear it." })
        }
    }
}

/**
 * Pays an earlier loan off with a new one (#615, ADR 0069 N13): what a top-up and a refinancing
 * have in common. The money passes through the account for what members are owed, in the posting
 * transaction of the payout, and the deposits pledged for the earlier loan are then pledged for the
 * new one. It checks no permission.
 */
@Component
@Suppress("LongParameterList") // Both loans, the ledger between them and what secures them.
class LoanRefinancing(
    private val movements: LoanMovementService,
    private val loans: LoanAccountStore,
    private val changes: LoanChangeChecks,
    private val reader: LoanRepaymentReader,
    private val repayments: LoanRepaymentPostings,
    private val pledges: LoanPledges,
    private val mappingSets: AccountMappingSets,
) {
    /** The loan that the application of [held] pays off, held, or null when it pays none off. */
    fun hold(
        held: HeldPayout,
        actorId: UUID,
    ): LoanToClear? {
        val application = held.application
        val loanId = application.replacedLoanId ?: return null
        val loan =
            changes.requireRunning(
                movements.hold(application.organisationId, loanId, actorId),
                application.memberId,
            )
        return LoanToClear.of(reader.of(loan))
    }

    /** Clears [earlier] with what [setAside] of the payout [disbursementId] put aside for it. */
    fun clear(
        earlier: LoanToClear,
        disbursementId: UUID,
        setAside: LoanMovement,
        actorId: UUID,
    ) {
        requireOneAccount(earlier, setAside)
        repayments.clearByLoan(earlier.of, earlier.plan, disbursementId, actorId)
    }

    /** Pledges for [loan] what the earlier one freed, up to all that it needs. */
    fun secure(
        loan: LoanAccount,
        planned: PlannedPayout,
        actorId: UUID,
    ) {
        val asked =
            planned.version.terms.security
                .firstOrNull { it.kind == SecurityKind.DEPOSITS } ?: return
        val cover =
            LoanPledges.coverOf(
                planned.approvedPrincipal,
                asked.coverPercent,
                loan.currencyCode,
            )
        if (pledges.raiseTo(PledgedLoan.of(loan), cover, actorId).signum() > 0) {
            conflict(
                LoanApplicationErrors.SECURITY_NOT_MET,
                "The member's deposits no longer cover what the loan needs of them.",
            )
        }
    }

    /**
     * Makes the loan that the payout [disbursementId] of [loan] cleared run again, with its
     * pledges; what [loan] still has pledged is what its acceptance pledged beside those.
     */
    fun undo(
        loan: LoanAccount,
        disbursementId: UUID,
        actorId: UUID,
    ) {
        val organisationId = loan.organisationId
        val earlier = loan.terms.replacesLoanId?.let { loans.find(organisationId, it) } ?: return
        val new = PledgedLoan.of(loan)
        val had = pledges.pledgedFor(new)
        pledges.lowerTo(new, BigDecimal.ZERO, actorId)
        repayments.undo(
            organisationId,
            actorId,
            loans.movementsNamed(earlier, LoanReferences.clearedBy(disbursementId)).single(),
        )
        val back = pledges.pledgedFor(PledgedLoan.of(earlier))
        pledges.raiseTo(new, (had - back).max(BigDecimal.ZERO), actorId)
    }

    /** The money has to leave the very account that it was put into. */
    private fun requireOneAccount(
        earlier: LoanToClear,
        setAside: LoanMovement,
    ) {
        val loan = earlier.of.loan
        val account =
            mappingSets.accountPosted(
                loan.organisationId,
                setAside.journalEntryId,
                AccountRole.MEMBER_PAYABLE,
            )
        val leaves =
            account != null &&
                mappingSets.postsOnly(
                    loan.organisationId,
                    ProductPosting(
                        eventCode = LoanPostingEvent.LOAN_REPAID_BY_LOAN.name,
                        productClass = null,
                        mappingSetId = earlier.of.terms.mappingSetId,
                        side = PostingSide.DEBIT,
                    ),
                    earlier.of.today,
                    account,
                )
        if (!leaves) {
            conflict(
                LoanPayoutErrors.MAPPING_INVALID,
                "The accounts of the two loans do not clear in one account.",
            )
        }
    }
}
