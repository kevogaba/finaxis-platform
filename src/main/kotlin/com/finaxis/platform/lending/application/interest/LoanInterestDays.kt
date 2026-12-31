package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.lending.application.accounts.LoanBatch
import com.finaxis.platform.lending.application.accounts.LoanBatchPosting
import com.finaxis.platform.lending.application.accounts.LoanEarningRules
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.accounts.LoanUpkeep
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The steps of a day of one product version in one branch (ADR 0069 N7). The loans are worked out
 * in batches that commit one by one, then the day is posted as one journal of whole minor units,
 * and what is less than one is carried to the next day. Each step locks the run and starts from
 * how far it is, so a run that stopped goes on where it was, and a finished one changes nothing.
 */
@Component
class LoanInterestDays(
    private val runs: LoanInterestRunStore,
    private val queue: LoanChargeQueue,
    private val upkeep: LoanUpkeep,
    private val ledger: LoanLedgerPosting,
) {
    /**
     * Works out the next batch of [run]; false when there is none left. A loan that is behind
     * catches up on all its days, and what an act on it had already worked out is counted.
     */
    @Transactional
    fun accrueBatch(
        run: LoanInterestRun,
        rules: LoanEarningRules,
    ): Boolean {
        val current = runs.lock(run)
        val loans = if (current.running) runs.nextToAccrue(current, ACCRUE_SIZE) else emptyList()
        if (loans.isEmpty()) return false
        val total = upkeep.accrue(batchOf(current.scope, rules, loans), current.accruedOn)
        runs.advance(current, loans.size, loans.last(), total)
        return true
    }

    /** Posts and ends [run], unless another job did. Runs inside the posting's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun finish(
        run: LoanInterestRun,
        rules: LoanEarningRules,
    ) {
        val current = runs.lock(run)
        if (!current.running) return
        val scope = current.scope
        val owed = current.carriedIn + current.totalAccrued
        val posted = LoanAmounts.postable(owed, scope.currencyCode)
        val journal =
            if (posted.signum() > 0) {
                ledger
                    .accrue(
                        LoanBatchPosting(
                            organisationId = scope.organisationId,
                            branchId = scope.branchId,
                            event = LoanPostingEvent.LOAN_INTEREST_ACCRUED,
                            amount = posted,
                            currencyCode = scope.currencyCode,
                            mappingSetId = rules.version.terms.mappingSetId,
                            on = current.accruedOn,
                            sourceId = current.id,
                            reference = current.id.toString(),
                        ),
                    ).journalEntryId
            } else {
                null
            }
        runs.finish(current, owed - posted, journal)
    }

    /**
     * Charges the next loans of [scope] what fell due on [dueOn]; false when there is none left.
     * Runs inside the posting's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun chargeBatch(
        scope: LoanInterestScope,
        rules: LoanEarningRules,
        dueOn: LocalDate,
    ): Boolean {
        val loans = queue.nextToCharge(scope, dueOn, CHARGE_SIZE)
        if (loans.isEmpty()) return false
        upkeep.charge(batchOf(scope, rules, loans), dueOn)
        return true
    }

    /**
     * Charges the next late loans of [scope] the penalties they cost by [today]; false when there
     * is none left. Runs inside the posting's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun penaliseBatch(
        scope: LoanInterestScope,
        rules: LoanEarningRules,
        today: LocalDate,
    ): Boolean {
        val loans = queue.nextToPenalise(scope, today, CHARGE_SIZE)
        if (loans.isEmpty()) return false
        upkeep.penalise(batchOf(scope, rules, loans), today)
        return true
    }

    private fun batchOf(
        scope: LoanInterestScope,
        rules: LoanEarningRules,
        loans: List<UUID>,
    ) = LoanBatch(scope.organisationId, scope.branchId, scope.currencyCode, rules, loans)

    private companion object {
        const val ACCRUE_SIZE = 1000

        /** Each loan writes a movement for each of its charges. */
        const val CHARGE_SIZE = 500
    }
}
