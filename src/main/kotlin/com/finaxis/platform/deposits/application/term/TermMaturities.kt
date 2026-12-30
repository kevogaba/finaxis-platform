package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.interest.MaturingTerms
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Ends the terms that are over after a day's interest, each in a transaction of its own (#596). A
 * term that ended is not found again, so repeating the day changes nothing. One whose instruction
 * cannot be followed still pays its interest; the money then waits and the member is told.
 */
@Component
class TermMaturities(
    private val terms: DepositTermStore,
    private val payments: InterestPayments,
    private val settlement: TermSettlement,
    private val transactions: PostingTransactions,
) : MaturingTerms {
    /** A term that waits for the pack to state the tax ends with a later day, so it holds none. */
    override fun waiting(run: InterestRun): Boolean =
        terms.over(run.scope, run.accruedOn.plusDays(1)).isNotEmpty() &&
            payments.taxPercent(run) != null

    /** Without a stated tax no interest can be paid, so the terms wait for the pack. */
    override fun settle(
        run: InterestRun,
        mappingSetId: UUID,
    ) {
        val over = terms.over(run.scope, run.accruedOn.plusDays(1))
        if (over.isEmpty()) return
        val taxPercent = payments.taxPercent(run) ?: return
        over.forEach { due ->
            val last = LastDay(run, mappingSetId, taxPercent, due)
            try {
                transactions.run("Ending a term as instructed") { settlement.follow(last) }
            } catch (refusal: ApplicationException) {
                // Not a refusal: the term may be followed on the job's next try.
                if (refusal.code == PostingErrorCodes.POSTING_RETRIES_EXHAUSTED) throw refusal
                logger.info(
                    "deposits.term_not_followed organisation={} term={} code={}",
                    run.scope.organisationId,
                    due.termId,
                    refusal.code,
                )
                transactions.run("Ending a term") { settlement.leave(last) }
            }
        }
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(TermMaturities::class.java)
    }
}
