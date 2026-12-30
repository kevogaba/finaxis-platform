package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.common.persistence.SystemActor
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Loans of one product version in one branch, of which the daily run works out some. */
data class LoanBatch(
    val organisationId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val rules: LoanEarningRules,
    val loanIds: List<UUID>,
) {
    override fun toString(): String = "LoanBatch(loans=${loanIds.size})"
}

/**
 * Keeps loans up to date (ADR 0069 N7, N8): the interest of every day that is over, the charges
 * that fell due and the penalties. An act on a loan locks it here first, so it never waits for the
 * daily run, which does the same for many loans at once. Both start from how far a loan is, so
 * nothing is earned or charged twice. What a loan earns by itself needs no audit row: the balance
 * and the movement say it, and nobody decided it.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class LoanUpkeep(
    private val positions: LoanPositionStore,
    private val earnings: LoanEarningsStore,
    private val today: LoanToday,
    private val ledger: LoanLedgerPosting,
) {
    /** Locks the loan [loanId] and brings it up to today, or null when there is none. */
    fun lock(
        organisationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ): LoanAccount? = positions.lock(organisationId, loanId)?.let { bringUp(it, actorId) }

    /** The same for the loan of an application whose payout still stands. */
    fun lockOfApplication(
        organisationId: UUID,
        applicationId: UUID,
        actorId: UUID,
    ): LoanAccount? =
        positions
            .lockOfApplication(organisationId, applicationId)
            ?.let { bringUp(it, actorId) }

    private fun bringUp(
        loan: LoanAccount,
        actorId: UUID,
    ): LoanAccount {
        val now = today.of(loan)
        if (now.earned !== loan) earnings.keep(listOf(now.earned), actorId)
        if (now.charges.isEmpty() && now.penalties.isEmpty()) return now.earned
        val mappingSetId =
            today
                .rulesOf(loan.organisationId, loan.productVersionId, now.today)
                .version.terms.mappingSetId
        (now.charges + now.penalties).forEach {
            val receipt =
                ledger.post(
                    LoanPosting(
                        loan = loan,
                        event = it.event,
                        parts = it.parts,
                        reference = it.reference,
                        mappingSetId = mappingSetId,
                        // Accounting posts for whoever acts, and for nobody else.
                        actorId = actorId,
                    ),
                )
            val posted = PostedLoanMovement(receipt.journalEntryId, receipt.businessDate)
            record(loan, it, posted, actorId)
        }
        return checkNotNull(positions.lock(loan.organisationId, loan.id))
    }

    /**
     * Brings the loans of [batch] up to [day] and answers what that adds to the interest they
     * owe, together with what earlier acts had brought them up by.
     */
    fun accrue(
        batch: LoanBatch,
        day: LocalDate,
    ): BigDecimal {
        val held = earnings.lockAll(batch.organisationId, batch.loanIds)
        val schedules = earnings.schedulesOf(held)
        val pending = pendingOn(held, schedules, batch, day)
        val earned =
            held.map {
                val basis =
                    batch.rules.basisOf(schedules[it.id].orEmpty(), pending[it.id].orEmpty())
                LoanAccrual.through(it, basis, day)
            }
        earnings.keep(earned.map(::counted), SystemActor.ID)
        return earned.sumOf { it.position.earnings.ahead }
    }

    /** The charges that fell due by [day] on [loans] and that they do not bear yet. */
    private fun pendingOn(
        loans: List<LoanAccount>,
        schedules: Map<UUID, List<LoanInstalment>>,
        batch: LoanBatch,
        day: LocalDate,
    ): Map<UUID, List<DueLoanCharge>> {
        val behind =
            loans.filter { LoanDueCharges.anyOf(it, schedules[it.id].orEmpty(), day) }
        if (behind.isEmpty()) return emptyMap()
        val requested = earnings.requested(batch.organisationId, behind.map { it.id }.toSet())
        return behind.associate {
            it.id to
                LoanDueCharges.of(
                    it,
                    schedules.getValue(it.id),
                    batch.rules.version.terms.charges,
                    requested.getValue(it.id),
                    day,
                )
        }
    }

    private fun counted(loan: LoanAccount): LoanAccount {
        val position = loan.position
        return loan.copy(
            position =
                position.copy(earnings = position.earnings.copy(ahead = BigDecimal.ZERO)),
        )
    }

    /**
     * Charges the loans of [batch] what fell due by [dueOn], their oldest instalment that is not
     * charged: one journal for each kind of charge, dated on that day, and a movement for each.
     */
    fun charge(
        batch: LoanBatch,
        dueOn: LocalDate,
    ) {
        val held = earnings.lockAll(batch.organisationId, batch.loanIds)
        val schedules = earnings.schedulesOf(held)
        val requested = earnings.requested(batch.organisationId, batch.loanIds.toSet())
        val charges = batch.rules.version.terms.charges
        held
            .flatMap { loan ->
                LoanDueCharges
                    .of(
                        loan,
                        schedules[loan.id].orEmpty(),
                        charges,
                        requested.getValue(loan.id),
                        dueOn,
                    ).map { loan to it }
            }.groupBy { (_, due) -> due.event }
            .values
            .forEach { postOnce(batch, dueOn, it) }
    }

    /**
     * Charges the late loans of [batch] the penalties they cost up to and with [today]: one
     * journal for each day that brought some, dated on it, and a movement for each penalty.
     */
    fun penalise(
        batch: LoanBatch,
        today: LocalDate,
    ) {
        val held = earnings.lockAll(batch.organisationId, batch.loanIds)
        val schedules = earnings.schedulesOf(held)
        val charged = earnings.penalised(batch.organisationId, batch.loanIds.toSet())
        val seen =
            held.map {
                val schedule = schedules[it.id].orEmpty()
                batch.rules.penalise(it, schedule, charged[it.id].orEmpty(), today)
            }
        earnings.keep(seen.map { (loan, _) -> loan }, SystemActor.ID)
        seen
            .flatMap { (loan, penalties) -> penalties.map { loan to it } }
            .groupBy { (_, penalty) -> penalty.on }
            .toSortedMap()
            .forEach { (on, due) -> postOnce(batch, on, due) }
    }

    /** Posts [due], all of one event, as one journal on [on], and records it on each loan. */
    private fun postOnce(
        batch: LoanBatch,
        on: LocalDate,
        due: List<Pair<LoanAccount, FallenDue>>,
    ) {
        val (first, what) = due.first()
        val receipt =
            ledger.accrue(
                LoanBatchPosting(
                    organisationId = batch.organisationId,
                    branchId = batch.branchId,
                    event = what.event,
                    amount = due.sumOf { (_, each) -> each.parts.total },
                    currencyCode = batch.currencyCode,
                    mappingSetId = batch.rules.version.terms.mappingSetId,
                    on = on,
                    // Its first loan is charged once for the day, so it names the batch.
                    sourceId = first.id,
                    reference = "$on:${first.id}",
                ),
            )
        val posted = PostedLoanMovement(receipt.journalEntryId, on)
        due.forEach { (loan, each) -> record(loan, each, posted, SystemActor.ID) }
    }

    private fun record(
        loan: LoanAccount,
        due: FallenDue,
        posted: PostedLoanMovement,
        actorId: UUID,
    ) {
        positions.apply(
            loan,
            NewLoanMovement(
                type = checkNotNull(due.event.movement),
                parts = due.parts,
                valueDate = posted.on,
                sourceReference = due.reference,
                journalEntryId = posted.journalEntryId,
                actorId = actorId,
            ),
        )
        if (due is DueLoanCharge) earnings.chargedTo(loan, due.dueOn, actorId)
    }
}
