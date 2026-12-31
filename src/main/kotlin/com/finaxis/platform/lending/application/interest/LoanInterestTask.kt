package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.accounting.PeriodCloseCheck
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.accounts.LoanToday
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Works out and posts what loans earned on every day that is over, what is due of them now, and
 * the charges and penalties of the days up to today (#612, #614, ADR 0069 N7, N8). It covers
 * calendar days, so a business date that jumped over a weekend leaves none out, and starts from
 * what is stored, so running it again changes nothing.
 */
@Component
class LoanInterestTask(
    private val runs: LoanInterestRunStore,
    private val queue: LoanChargeQueue,
    private val days: LoanInterestDays,
    private val today: LoanToday,
    private val transactions: PostingTransactions,
    private val tenants: LendingTenantLookup,
) : DayLeftTask {
    override val name = "loan-interest"

    /** One product or branch that fails, such as for a missing account, stops no other. */
    override fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    ) {
        val current = tenants.currentBusinessDate(organisationId) ?: businessDate.plusDays(1)
        val failures =
            runs.scopes(organisationId).mapNotNull { scope ->
                runCatching {
                    accrueUntil(scope, maxOf(businessDate, current.minusDays(1)))
                    chargeUntil(scope, current)
                    penaliseUntil(scope, current)
                }.onFailure {
                    logger.warn(
                        "lending.interest_failed organisation={} product_version={} branch={} " +
                            "failure={}",
                        organisationId,
                        scope.productVersionId,
                        scope.branchId,
                        it.javaClass.name,
                    )
                }.exceptionOrNull()
            }
        failures.firstOrNull()?.let { throw it }
    }

    private fun accrueUntil(
        scope: LoanInterestScope,
        through: LocalDate,
    ) {
        var day = runs.nextDay(scope)
        while (day != null && day <= through) {
            val rules = rulesOf(scope, day)
            val run = runs.start(scope, day)
            do {
                val more = days.accrueBatch(run, rules)
            } while (more)
            transactions.run("Posting a day's loan interest") { days.finish(run, rules) }
            day = day.plusDays(1)
        }
    }

    private fun chargeUntil(
        scope: LoanInterestScope,
        through: LocalDate,
    ) {
        var dueOn = queue.nextChargeDate(scope, through)
        while (dueOn != null) {
            val on: LocalDate = dueOn
            val rules = rulesOf(scope, on)
            do {
                var more = false
                transactions.run("Charging loans") { more = days.chargeBatch(scope, rules, on) }
            } while (more)
            dueOn = queue.nextChargeDate(scope, through)
        }
    }

    private fun penaliseUntil(
        scope: LoanInterestScope,
        through: LocalDate,
    ) {
        val rules = rulesOf(scope, through)
        do {
            var more = false
            transactions.run("Charging penalties") {
                more = days.penaliseBatch(scope, rules, through)
            }
        } while (more)
    }

    private fun rulesOf(
        scope: LoanInterestScope,
        day: LocalDate,
    ) = today.rulesOf(scope.organisationId, scope.productVersionId, day)

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(LoanInterestTask::class.java)
    }
}

/** A period waits for the interest of its last day and the charges and penalties of its days. */
@Component
class LoanInterestCloseCheck(
    private val runs: LoanInterestRunStore,
    private val queue: LoanChargeQueue,
) : PeriodCloseCheck {
    override fun outstanding(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): String? =
        "The interest and charges of loans are not posted for every day of the period yet.".takeIf {
            runs.scopes(organisationId).any { scope ->
                runs.nextDay(scope)?.let { it <= endDate } ?: false ||
                    queue.nextChargeDate(scope, endDate) != null ||
                    queue.nextToPenalise(scope, endDate, 1).isNotEmpty()
            }
        }
}
