package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.LoanStatus
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * How far a loan is after something happened to it (ADR 0069 N10): the schedule that runs, whether
 * it is closed, and what is due. [LoanMovementService] is its one caller and holds the loan.
 */
@Component
class LoanProgress(
    private val progress: LoanProgressStore,
    private val loans: LoanAccountStore,
    private val versions: LoanProductVersionStore,
    private val tenants: LendingTenantLookup,
    private val pledges: LoanPledges,
) {
    /** The number of the next schedule of [loan]. */
    fun nextScheduleVersion(loan: LoanAccount): Int = progress.nextScheduleVersion(loan)

    /** Closes [loan] on [on]; nothing is pledged for it any longer. */
    fun close(
        loan: LoanAccount,
        on: LocalDate,
        actorId: UUID,
    ) {
        progress.close(loan, on, actorId)
        pledges.lowerTo(PledgedLoan.of(loan), BigDecimal.ZERO, actorId)
    }

    /**
     * Keeps as much of the borrower's deposits pledged as [loan] still needs (N11): frees what is
     * too much, and [again] pledges as much as there is, after a repayment was undone or paid out
     * of the pledged deposits themselves. What is missing then never stops it: a cheque that
     * bounced has to be recorded either way.
     */
    fun secure(
        loan: LoanAccount,
        again: Boolean,
        actorId: UUID,
    ) {
        val terms = checkNotNull(versions.find(loan.organisationId, loan.productVersionId)).terms
        val asked = terms.security.firstOrNull { it.kind == SecurityKind.DEPOSITS } ?: return
        val left = loan.terms.approvedPrincipal - progress.repaidPrincipal(loan)
        val cover =
            LoanPledges.coverOf(
                left.max(BigDecimal.ZERO),
                asked.coverPercent,
                loan.currencyCode,
            )
        if (again) pledges.raiseTo(PledgedLoan.of(loan), cover, actorId)
        pledges.lowerTo(PledgedLoan.of(loan), cover, actorId)
    }

    /** Works out what is due on the loan as it is now, on [today], and keeps it. */
    fun refresh(
        loan: LoanAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        val now = current(loan)
        progress.keepDue(now, LoanDues.on(now, loans.runningSchedule(now), today), actorId)
    }

    /**
     * Takes [loan] back to before [movement], which is about to be undone, and answers the loan as
     * it then is. A closed loan runs again; the schedule that an early repayment made is left for
     * the one before it.
     */
    fun backTo(
        loan: LoanAccount,
        movement: LoanMovement,
        actorId: UUID,
    ): LoanAccount {
        if (loan.status == LoanStatus.CLOSED) reopen(loan, movement, actorId)
        if (movement.type in SETTLING && !movement.clearsLoan) unschedule(loan, movement, actorId)
        return current(loan)
    }

    /** What the principal that [movement] lent has earned on [loan]; null when it lent none. */
    fun earnedBy(
        loan: LoanAccount,
        movement: LoanMovement,
    ): BigDecimal? {
        if (movement.type !in LENDING) return null
        val version = checkNotNull(versions.find(loan.organisationId, loan.productVersionId))
        val today = tenants.requireBusinessDate(loan.organisationId)
        return LoanAccrual
            .givenBack(
                loan,
                version.terms.interest,
                movement.parts.principal,
                movement.valueDate,
                today,
            ).takeIf { it.signum() > 0 }
    }

    private fun reopen(
        loan: LoanAccount,
        movement: LoanMovement,
        actorId: UUID,
    ) {
        // Nothing undoes a waiver, so it never stands in the way of a cheque that bounced.
        val waived = loans.movementsNamed(loan, LoanReferences.WAIVER).any { it.clearsLoan }
        if (!movement.clearsLoan && !waived) {
            conflict(
                LoanAccountErrors.CLOSED,
                "The loan is closed. Undo the repayment that cleared it first.",
            )
        }
        // The member had paid it, so the days in between earn nothing.
        val yesterday = tenants.requireBusinessDate(loan.organisationId).minusDays(1)
        progress.reopen(loan, yesterday, actorId)
    }

    private fun unschedule(
        loan: LoanAccount,
        movement: LoanMovement,
        actorId: UUID,
    ) {
        val made = movement.madeScheduleVersion
        if (loan.scheduleVersion != (made ?: movement.scheduleVersion)) rescheduled()
        if (made != null) {
            if (progress.isSettledUnder(loan, made)) rescheduled()
            progress.returnTo(loan, movement.scheduleVersion, actorId)
        }
    }

    private fun current(loan: LoanAccount): LoanAccount =
        checkNotNull(loans.find(loan.organisationId, loan.id))

    private fun rescheduled(): Nothing =
        conflict(
            LoanAccountErrors.RESCHEDULED_SINCE,
            "The loan has a later schedule that counts on this. It can no longer be undone.",
        )

    /** What a movement settles of the running schedule. */
    companion object {
        /** The movements that settle what a schedule asks for. */
        val SETTLING = setOf(LoanMovementType.REPAYMENT, LoanMovementType.WAIVER)
        private val LENDING = setOf(LoanMovementType.DISBURSEMENT, LoanMovementType.CHARGE)

        /** What [parts], taken off by a movement of [type] or given back by its undoing, settle. */
        fun settledBy(
            type: LoanMovementType,
            parts: LoanParts,
        ): ScheduleSettlement =
            if (type in SETTLING) {
                ScheduleSettlement(parts.principal.negate(), parts.interest.negate())
            } else {
                ScheduleSettlement()
            }
    }
}
