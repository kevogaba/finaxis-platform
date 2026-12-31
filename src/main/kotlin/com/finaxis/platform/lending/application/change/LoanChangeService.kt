package com.finaxis.platform.lending.application.change

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountStore
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.MoveLoanCommand
import com.finaxis.platform.lending.application.accounts.RescheduleLoanCommand
import com.finaxis.platform.lending.application.accounts.runningSchedule
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.applications.LoanApplicationRecords
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanChangeChecks
import com.finaxis.platform.lending.application.applications.LoanSubmissionChecks
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.payout.LoanPayoutErrors
import com.finaxis.platform.lending.application.payout.LoanPayoutPermissionGuard
import com.finaxis.platform.lending.application.payout.LoanSchedules
import com.finaxis.platform.lending.application.payout.RunningDebt
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationKind
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** An application after its loan got the schedule it asked for. */
data class AppliedLoanChange(
    val application: LoanApplication,
    val restructure: LoanRestructure,
)

/** What a new schedule does to a loan that the caller holds. It checks no permission. */
@Component
class LoanRescheduling(
    private val movements: LoanMovementService,
    private val changes: LoanChangeChecks,
    private val quotes: LoanApplicationQuotes,
    private val loans: LoanAccountStore,
    private val restructures: LoanRestructureStore,
) {
    /** Gives the loan that [application] names its new schedule on [today]. */
    fun apply(
        application: LoanApplication,
        today: LocalDate,
        actorId: UUID,
    ): Pair<LoanAccount, LoanRestructure> {
        val change = checkNotNull(application.change)
        val before =
            changes.requireRunning(
                movements.hold(application.organisationId, change.loanId, actorId),
                application.memberId,
            )
        val added =
            if (change.kind == LoanApplicationKind.RESTRUCTURE) {
                capitalise(before, application.id, actorId)
            } else {
                null
            }
        val owed = before.position.owed.principal + (added?.parts?.principal ?: BigDecimal.ZERO)
        if (owed > application.amount) {
            conflict(
                LoanApplicationErrors.BELOW_WHAT_IS_OWED,
                "More is owed on the loan now than was approved.",
            )
        }
        val after =
            movements.reschedule(
                RescheduleLoanCommand(
                    before.organisationId,
                    actorId,
                    before.id,
                    scheduleOf(application, before, added, today),
                ),
            )
        return after to
            restructures.insert(
                after,
                NewLoanRestructure(
                    applicationId = application.id,
                    kind = change.kind,
                    versions = ScheduleChange(before.scheduleVersion, after.scheduleVersion),
                    daysPastDueBefore = before.position.daysPastDue,
                    capitalisedMovementId = added?.id,
                    appliedOn = today,
                    appliedBy = actorId,
                ),
            )
    }

    /** Adds the interest that is due and every charge to the principal; null when there is none. */
    private fun capitalise(
        loan: LoanAccount,
        applicationId: UUID,
        actorId: UUID,
    ): LoanMovement? {
        val position = loan.position
        val owed = position.owed
        val interest = position.interestDue
        val added = interest + owed.fees + owed.penalty
        if (added.signum() <= 0) return null
        return movements.move(
            MoveLoanCommand(
                organisationId = loan.organisationId,
                actorId = actorId,
                loanId = loan.id,
                event = LoanPostingEvent.LOAN_ARREARS_CAPITALISED,
                parts =
                    LoanParts(
                        added,
                        interest.negate(),
                        owed.fees.negate(),
                        owed.penalty.negate(),
                    ),
                reference = LoanReferences.restructure(applicationId),
                // What is due is in whole cents; what was earned may be a part of one below it.
                interestAdjustment = (interest - owed.interest).takeIf { it.signum() > 0 },
            ),
        )
    }

    private fun scheduleOf(
        application: LoanApplication,
        before: LoanAccount,
        added: LoanMovement?,
        today: LocalDate,
    ): List<LoanInstalment> {
        val quoted = quotes.of(application, application.amount, today)
        val owed = before.position.owed
        val gone = added?.parts?.interest?.negate() ?: BigDecimal.ZERO
        val repayment = quoted.version.terms.repayment
        val due = loans.runningSchedule(before).filter { it.dueOn <= today }
        // The grace of the loan is over: its later instalments are numbered beyond it.
        val passed =
            maxOf(
                due.maxOfOrNull { it.number } ?: 0,
                repayment.principalGrace,
                repayment.interestGrace,
            )
        return LoanSchedules.anew(
            quoted.version.terms,
            quoted.quote,
            RunningDebt(
                principal = owed.principal + (added?.parts?.principal ?: BigDecimal.ZERO),
                accrued = (owed.interest - gone).max(BigDecimal.ZERO),
                currencyCode = before.currencyCode,
            ),
            passed,
        ) ?: conflict(
            LoanApplicationErrors.BELOW_WHAT_IS_OWED,
            "Too little is owed for so many instalments.",
        )
    }
}

/**
 * Carries out an accepted application for a new schedule (#615, ADR 0069 N13). Nothing is paid out,
 * but it is the last act on the application, so whoever may pay a loan out does it. It joins the
 * posting transaction of its caller.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LoanChangeService(
    private val access: LoanPayoutPermissionGuard,
    private val submissions: LoanSubmissionChecks,
    private val rescheduling: LoanRescheduling,
    private val records: LoanApplicationRecords,
    private val auditService: AuditService,
) {
    /** Applies the application [target]. */
    fun apply(
        actor: LendingActor,
        target: LoanApplicationTarget,
    ): AppliedLoanChange {
        val held = access.lock(actor, target, setOf(LoanApplicationStatus.ACCEPTED))
        val application = held.application
        if (!application.kind.reschedules) {
            conflict(
                LoanPayoutErrors.WRONG_KIND,
                "The application is for money and is paid out.",
            )
        }
        submissions.requireEligible(held.standing)
        val (loan, restructure) = rescheduling.apply(application, held.today, actor.actorId)
        val after =
            records.states.apply(actor.actorId, application, LoanApplicationTransition.DISBURSE)
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_CHANGE_APPLY,
                actor.actorId,
                loan,
                mapOf(
                    "loanApplicationId" to application.id.toString(),
                    "kind" to restructure.kind.name,
                    "fromScheduleVersion" to restructure.versions.from,
                    "toScheduleVersion" to restructure.versions.to,
                ),
            ),
        )
        return AppliedLoanChange(after, restructure)
    }
}
