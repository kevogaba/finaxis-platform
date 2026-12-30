package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.deposits.domain.DailyInterest
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.InterestRunStatus
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.deposits.domain.isDueOn
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal

/**
 * One day's interest of one product in one branch (ADR 0068 N5). The accounts are worked out in
 * batches that commit one by one, then the day is posted as one journal of whole minor units, and
 * what is less than one is carried to the next day. Each step locks the run and starts from how
 * far it is, so a run that stopped goes on where it was, and a finished one changes nothing.
 */
@Component
class InterestAccruals(
    private val runs: InterestRunStore,
    private val earned: EarnedInterestStore,
    private val ledger: InterestLedgerPosting,
) {
    /**
     * Works out the next batch of [run]; false when there is none left. An account that is behind,
     * such as one an opening batch brought in with an earlier date, catches up on all its days.
     */
    @Transactional
    fun accrueBatch(
        run: InterestRun,
        terms: InterestTerms,
    ): Boolean {
        val current = runs.lock(run)
        val accounts =
            if (current.status == InterestRunStatus.RUNNING) {
                earned.nextToAccrue(current, BATCH_SIZE)
            } else {
                emptyList()
            }
        if (accounts.isEmpty()) return false
        val batch = accrued(current, accounts, DailyInterest(terms::on))
        earned.accrue(current, batch)
        runs.advance(current, batch, accounts.last().accountId)
        return true
    }

    /** Posts and ends [run], unless another job did. Runs inside the posting's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun finish(
        run: InterestRun,
        terms: InterestTerms,
    ) {
        val current = runs.lock(run)
        if (current.status != InterestRunStatus.RUNNING) return
        val inForce = terms.on(current.accruedOn)
        val currency = current.scope.currencyCode
        val owed = current.carriedIn + current.totalAccrued
        val posted = DepositAmounts.postable(owed, currency)
        val journal =
            if (posted.signum() > 0) {
                ledger
                    .post(
                        InterestPosting(
                            current,
                            DepositPostingEvent.SAVINGS_INTEREST_ACCRUED,
                            posted,
                            checkNotNull(inForce).mappingSetId,
                        ),
                    ).journalEntryId
            } else {
                null
            }
        // A term deposit is paid when its term ends, whatever the month says.
        val due =
            current.scope.productType !in TERM_TYPES &&
                (inForce?.interestPayment ?: InterestPayment.NONE).isDueOn(current.accruedOn) &&
                earned.anyOwed(current.scope, DepositAmounts.minorUnit(currency))
        runs.finish(
            current,
            if (due) InterestRunStatus.PAYMENT_DUE else InterestRunStatus.POSTED,
            owed - posted,
            journal,
        )
    }

    private fun accrued(
        run: InterestRun,
        accounts: List<EarningAccount>,
        interest: DailyInterest,
    ): AccruedBatch {
        var total = BigDecimal.ZERO
        var notTakenBack = BigDecimal.ZERO
        val accrued =
            accounts.associate { account ->
                val gained =
                    account.terms?.sumOf { it.between(account.nextDay, run.accruedOn) }
                        ?: interest.between(
                            account.nextDay,
                            run.accruedOn,
                            account.balance,
                            account.movements,
                        )
                val undone =
                    account.undoneOn
                        .filter { it <= run.accruedOn }
                        .sumOf { interest.onUndone(it, account.history) }
                // Interest that was paid already stays paid; the member never owes any.
                val now = account.accrued + gained - undone
                val stored = now.max(BigDecimal.ZERO)
                total += stored - account.accrued
                notTakenBack += stored - now
                account.accountId to stored
            }
        return AccruedBatch(accrued, total, notTakenBack)
    }

    private companion object {
        const val BATCH_SIZE = 1000
    }
}
