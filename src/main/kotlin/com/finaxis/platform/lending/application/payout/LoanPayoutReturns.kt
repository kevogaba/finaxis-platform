package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutSource
import com.finaxis.platform.common.payments.ReturnedPayout
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.RescheduleLoanCommand
import com.finaxis.platform.lending.application.accounts.isOverdue
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.applications.LoanApplicationRecords
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Takes a payout that never arrived off its loan, with the charges it bore (ADR 0069 N13). */
@Component
class LoanPayoutUndoing(
    private val movements: LoanMovementService,
    private val loans: LoanAccountStore,
    private val versions: LoanProductVersionStore,
    private val refinancing: LoanRefinancing,
) {
    /** The loan of the application [applicationId], locked. */
    fun lock(
        organisationId: UUID,
        applicationId: UUID,
        actorId: UUID,
    ): LoanAccount = checkNotNull(movements.ofApplication(organisationId, applicationId, actorId))

    /** Reverses the postings of the payout [disbursementId]; returns the loan after them. */
    fun reverse(
        loan: LoanAccount,
        disbursementId: UUID,
        actorId: UUID,
    ): LoanAccount {
        val payout = LoanReferences.payout(disbursementId)
        loans
            .movementsNamed(loan, payout)
            .forEach {
                movements.reverse(loan.organisationId, actorId, loan.id, it.sourceReference)
            }
        return checkNotNull(loans.find(loan.organisationId, loan.id))
    }

    /**
     * Cancels [loan], of which nothing reached the member. The earlier loan that the payout
     * [disbursementId] had cleared runs again.
     */
    fun cancel(
        loan: LoanAccount,
        disbursementId: UUID,
        today: LocalDate,
        actorId: UUID,
    ) {
        if (loan.position.owed.total
                .signum() != 0
        ) {
            conflict(
                LoanPayoutErrors.REPAID_SINCE,
                "Something else happened to the loan since. Undo that first.",
            )
        }
        movements.cancel(loan.organisationId, actorId, loan.id, today)
        refinancing.undo(loan, disbursementId, actorId)
    }

    /**
     * Spreads what is still owed on [loan] over the instalments left. Its schedule stays when
     * something of it is overdue, so that nothing overdue is forgotten, or when none is left.
     */
    fun reschedule(
        loan: LoanAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        val running = loans.runningSchedule(loan)
        if (loan.isOverdue(running, today)) return
        val version = checkNotNull(versions.find(loan.organisationId, loan.productVersionId))
        LoanSchedules
            .rest(
                version.terms,
                running,
                RunningDebt(
                    loan.position.owed.principal,
                    loan.position.owed.interest,
                    loan.currencyCode,
                ),
                today,
            )?.let {
                movements.reschedule(
                    RescheduleLoanCommand(loan.organisationId, actorId, loan.id, it),
                )
            }
    }
}

/**
 * Answers for the payouts of loans (#610): when one fails or is cancelled, the member owes nothing
 * for it. A failure is recorded by another person than approved the payout, so it asks for no
 * second one here. Payments calls it once for a payout, with the member locked.
 */
@Component
class LoanPayoutReturns(
    private val records: LoanApplicationRecords,
    private val disbursements: LoanDisbursementStore,
    private val undoing: LoanPayoutUndoing,
    private val loans: LoanAccountStore,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) : PayoutSource {
    override val sourceModule: String = LoanLedgerPosting.SOURCE_MODULE

    /** Every way but cash (ADR 0069 N13). */
    override val channels: Set<PayoutChannel> = PayoutChannel.entries.toSet() - PayoutChannel.CASH

    override fun returned(payout: ReturnedPayout) {
        val organisationId = payout.organisationId
        val disbursement =
            checkNotNull(
                disbursements.find(
                    organisationId,
                    LoanReferences.payoutOf(payout.sourceReference),
                ),
            )
        val applicationId =
            checkNotNull(loans.find(organisationId, disbursement.loanId)?.applicationId)
        val application =
            checkNotNull(records.applications.find(organisationId, applicationId, true))
        val loan = undoing.lock(organisationId, applicationId, payout.actorId)
        val today = tenants.requireBusinessDate(organisationId, lock = true)
        disbursements.markReturned(disbursement, today, payout.actorId)
        val after = undoing.reverse(loan, disbursement.id, payout.actorId)
        if (disbursements.standing(after).isEmpty()) {
            undoing.cancel(after, disbursement.id, today, payout.actorId)
            records.states.apply(
                payout.actorId,
                application,
                LoanApplicationTransition.PAYOUT_RETURNED,
            )
        } else {
            undoing.reschedule(after, today, payout.actorId)
            records.applications.touch(application, payout.actorId)
        }
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_PAYOUT_RETURN,
                payout.actorId,
                after,
                mapOf("disbursementId" to disbursement.id.toString()),
            ),
        )
    }
}
