package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationRecords
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

/** Pay out an accepted loan. Charges are not among what a caller may say. */
data class PayOutLoanCommand(
    val target: LoanApplicationTarget,
    val channel: LoanPayoutChannel,
    /** What of the approved amount to pay out; null for all that is left. */
    val amount: BigDecimal?,
) {
    override fun toString(): String = "PayOutLoanCommand(channel=$channel)"
}

/** An application after a payout of its loan. */
data class LoanPayout(
    val application: LoanApplication,
    val disbursement: LoanDisbursement,
)

/** Where a payout is recorded: the payout itself, and the application it is of. */
@Component
class LoanPayoutRecords(
    private val disbursements: LoanDisbursementStore,
    private val records: LoanApplicationRecords,
) {
    /** Records [new] for [loan] and moves [application] on. */
    fun paid(
        application: LoanApplication,
        loan: LoanAccount,
        new: NewLoanDisbursement,
    ): LoanPayout {
        val disbursement = disbursements.insert(loan, new)
        val after =
            if (application.status == LoanApplicationStatus.ACCEPTED) {
                records.states.apply(
                    new.authorisedBy,
                    application,
                    LoanApplicationTransition.DISBURSE,
                )
            } else {
                records.applications.touch(application, new.authorisedBy)
            }
        return LoanPayout(after, disbursement)
    }
}

/**
 * Pays an accepted loan out, whole or in parts (#610, ADR 0069 N8, N13): the loan and its schedule,
 * the principal, the charges, an earlier loan that it pays off (#615) and the way to the member,
 * together or not at all. It joins the
 * posting transaction of its caller.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LoanPayoutService(
    private val access: LoanPayoutPermissionGuard,
    private val planner: LoanPayoutPlanner,
    private val postings: LoanPayoutPostings,
    private val delivery: LoanPayoutDelivery,
    private val records: LoanPayoutRecords,
    private val auditService: AuditService,
) {
    /** Pays out [command]. */
    fun payOut(
        actor: LendingActor,
        command: PayOutLoanCommand,
    ): LoanPayout {
        val held = access.lock(actor, command.target)
        val running = postings.loanOf(held, actor.actorId)
        val replaced = if (running == null) postings.replacedBy(held, actor.actorId) else null
        val planned = planner.plan(held, running, command.amount, replaced)
        val drawdown = planned.drawdown
        if (drawdown.net.signum() > 0) {
            delivery.requireWay(planned.version, command.channel, held.today)
        }
        val loan = postings.prepare(held, running, planned, actor.actorId)
        // The postings and the payout carry the id, so it is made before the row.
        val id = uuidV7()
        val route =
            postings.post(loan, id, planned, command.channel, actor.actorId)?.let {
                delivery.send(
                    MoneyOnItsWay(id, loan, drawdown.net, it.journalEntryId, actor.actorId),
                    command.channel,
                )
            }
        val payout =
            records.paid(
                held.application,
                loan,
                NewLoanDisbursement(
                    id = id,
                    amounts =
                        DisbursedAmounts(drawdown.gross, drawdown.charged, drawdown.cleared),
                    route = route,
                    authorisedBy = actor.actorId,
                ),
            )
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_PAY_OUT,
                actor.actorId,
                loan,
                listOfNotNull(
                    "disbursementId" to id.toString(),
                    "trancheNumber" to payout.disbursement.tranche,
                    route?.let { "channel" to it.channel.name },
                    replaced?.let { "replacedLoanId" to it.id.toString() },
                ).toMap(),
            ),
        )
        return payout
    }
}
