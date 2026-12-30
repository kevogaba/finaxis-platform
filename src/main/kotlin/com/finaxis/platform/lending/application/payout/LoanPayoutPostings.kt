package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.lending.application.accounts.AgreedLoan
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.MoveLoanCommand
import com.finaxis.platform.lending.application.accounts.OpenLoanCommand
import com.finaxis.platform.lending.application.accounts.RescheduleLoanCommand
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Opens the loan of an application, or runs it on, and posts a payout and its charges to it. */
@Component
class LoanPayoutPostings(
    private val movements: LoanMovementService,
) {
    /** The loan of the application of [held], locked, or null before its first payout. */
    fun loanOf(
        held: HeldPayout,
        actorId: UUID,
    ): LoanAccount? =
        movements.ofApplication(held.application.organisationId, held.application.id, actorId)

    /** The loan [planned] is paid to: a new one, or [loan] on its next schedule. */
    fun prepare(
        held: HeldPayout,
        loan: LoanAccount?,
        planned: PlannedPayout,
        actorId: UUID,
    ): LoanAccount =
        if (loan == null) {
            movements.open(openingOf(held, planned, actorId))
        } else {
            movements.reschedule(
                RescheduleLoanCommand(
                    loan.organisationId,
                    actorId,
                    loan.id,
                    planned.schedule,
                ),
            )
        }

    /** Posts what goes to the member and each charge; returns the first. */
    fun post(
        loan: LoanAccount,
        disbursementId: UUID,
        planned: PlannedPayout,
        channel: LoanPayoutChannel,
        actorId: UUID,
    ): LoanMovement {
        fun add(
            event: LoanPostingEvent,
            amount: BigDecimal,
            reference: String,
        ) = movements.move(
            MoveLoanCommand(
                organisationId = loan.organisationId,
                actorId = actorId,
                loanId = loan.id,
                event = event,
                parts = LoanParts(principal = amount),
                reference = reference,
            ),
        )

        val toMember =
            if (channel == LoanPayoutChannel.SAVINGS) {
                LoanPostingEvent.LOAN_PAID_TO_SAVINGS
            } else {
                LoanPostingEvent.LOAN_PAID_OUT
            }
        val paid =
            add(toMember, planned.drawdown.net, LoanReferences.payout(disbursementId))
        planned.drawdown.charges.forEach {
            add(
                LoanPostingEvent.of(it.charge),
                it.amount,
                LoanReferences.payoutCharge(disbursementId, it.charge.code),
            )
        }
        return paid
    }

    private fun openingOf(
        held: HeldPayout,
        planned: PlannedPayout,
        actorId: UUID,
    ): OpenLoanCommand {
        val application = held.application
        return OpenLoanCommand(
            organisationId = application.organisationId,
            actorId = actorId,
            memberId = application.memberId,
            branchId = application.branchId,
            applicationId = application.id,
            productVersionId = planned.version.id,
            terms =
                AgreedLoan(
                    annualRate = planned.version.terms.interest.annualRate,
                    approvedPrincipal = planned.approvedPrincipal,
                    instalments = planned.schedule.size,
                    disbursedOn = held.today,
                    maturesOn = planned.schedule.last().dueOn,
                    replacesLoanId = null,
                ),
            schedule = planned.schedule,
        )
    }
}
