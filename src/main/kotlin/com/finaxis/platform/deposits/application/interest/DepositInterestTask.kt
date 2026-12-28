package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.accounting.PeriodCloseCheck
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.TERM_TYPES
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Ends the fixed and call deposits whose last day is worked out (#596). */
interface MaturingTerms {
    /** Whether a term of the scope of [run], the newest finished one, has yet to end with it. */
    fun waiting(run: InterestRun): Boolean

    /** Ends each term of the scope of [run], the newest finished one, that is over after it. */
    fun settle(
        run: InterestRun,
        mappingSetId: UUID,
    )
}

/** The types whose accounts earn interest day by day, of whichever family. */
private val ACCRUING = FamilyPolicy.all.flatMap { it.accruingTypes }.toSet()

/**
 * Works out and posts the interest of every day that is over, and pays it when it is due (#592, ADR
 * 0068 N5). It covers calendar days, so a business date that jumped over a weekend leaves none
 * out, and starts from what is stored, so running it again changes nothing.
 */
@Component
@Suppress("LongParameterList") // The steps of a day.
class DepositInterestTask(
    private val runs: InterestRunStore,
    private val versions: DepositProductVersionStore,
    private val accruals: InterestAccruals,
    private val payments: InterestPayments,
    private val maturing: MaturingTerms,
    private val transactions: PostingTransactions,
    private val tenants: DepositTenantLookup,
) : DayLeftTask {
    override val name = "deposit-interest"

    /** One product or branch that fails, such as for a missing account, stops no other. */
    override fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        val yesterday = tenants.currentBusinessDate(organisationId)?.minusDays(1)
        val through = maxOf(businessDate, yesterday ?: businessDate)
        val failures =
            runs.scopes(organisationId, ACCRUING).mapNotNull { scope ->
                runCatching { bringUpTo(scope, through) }
                    .onFailure {
                        logger.warn(
                            "deposits.interest_failed organisation={} product={} branch={} " +
                                "failure={}",
                            organisationId,
                            scope.productId,
                            scope.branchId,
                            it.javaClass.name,
                        )
                    }.exceptionOrNull()
            }
        failures.firstOrNull()?.let { throw it }
    }

    private fun bringUpTo(
        scope: InterestScope,
        through: LocalDate,
    ) {
        val terms = InterestTerms(scope, versions)
        // A day may be done and its payment not, when a job stopped in between. It is paid and its
        // terms end before the next day is worked out, because what they leave earns from that day
        // on. The next day is read first, so another job cannot finish one unseen in between.
        var day = runs.nextDay(scope)
        pay(scope, terms)
        endTerms(scope, terms)
        while (day != null && day <= through) {
            val run = runs.start(scope, day)
            do {
                val more = accruals.accrueBatch(run, terms)
            } while (more)
            transactions.run("Posting a day's interest") { accruals.finish(run, terms) }
            endTerms(scope, terms)
            pay(scope, terms)
            day = day.plusDays(1)
        }
    }

    /** A term that is over ends with the interest of its last day, even if that was earlier. */
    private fun endTerms(
        scope: InterestScope,
        terms: InterestTerms,
    ) {
        if (scope.productType !in TERM_TYPES) return
        val run = runs.newestFinished(scope) ?: return
        val inForce = terms.on(run.accruedOn) ?: return
        maturing.settle(run, inForce.mappingSetId)
    }

    private fun pay(
        scope: InterestScope,
        terms: InterestTerms,
    ) {
        val due = payments.due(scope, terms) ?: return
        var after: UUID? = null
        do {
            transactions.run("Paying interest") { after = payments.payBatch(due, after) }
        } while (after != null)
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(DepositInterestTask::class.java)
    }
}

/**
 * A period waits for the interest of its last day, which belongs in it (ADR 0068 N5), and for the
 * terms that end with it, whose interest is paid on that day.
 */
@Component
class DepositInterestCloseCheck(
    private val runs: InterestRunStore,
    private val payments: InterestPayments,
    private val versions: DepositProductVersionStore,
    private val maturing: MaturingTerms,
) : PeriodCloseCheck {
    override fun outstanding(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): String? =
        "The interest of savings is not posted and paid for every day of the period yet.".takeIf {
            runs.scopes(organisationId, ACCRUING).any { scope ->
                runs.nextDay(scope)?.let { it <= endDate } ?: false ||
                    paysBy(scope, endDate) ||
                    endsBy(scope, endDate)
            }
        }

    /** Whether the job stopped before it paid a day that is dated on [endDate] or earlier. */
    private fun paysBy(
        scope: InterestScope,
        endDate: LocalDate,
    ): Boolean =
        payments.due(scope, InterestTerms(scope, versions))?.let { it.run.accruedOn <= endDate }
            ?: false

    /** Whether the job stopped before it ended a term with a day that is [endDate] or earlier. */
    private fun endsBy(
        scope: InterestScope,
        endDate: LocalDate,
    ): Boolean =
        scope.productType in TERM_TYPES &&
            runs.newestFinished(scope)?.let { it.accruedOn <= endDate && maturing.waiting(it) }
                ?: false
}
