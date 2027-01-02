package com.finaxis.platform.architecture

import com.finaxis.platform.lending.application.accounts.LoanEarningsStore
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.LoanPositionStore
import com.finaxis.platform.lending.application.accounts.LoanToday
import com.finaxis.platform.lending.application.accounts.LoanUpkeep
import com.finaxis.platform.lending.application.applications.LoanApplicationQuotes
import com.finaxis.platform.lending.application.interest.LoanAccrualStops
import com.finaxis.platform.lending.application.interest.LoanInterestDays
import com.finaxis.platform.lending.application.opening.LoanOpeningDetail
import com.finaxis.platform.lending.application.opening.LoanOpeningJudge
import com.finaxis.platform.lending.application.opening.LoanOpeningLedger
import com.finaxis.platform.lending.application.query.LoanOverviewQueryService
import com.finaxis.platform.lending.application.security.SecuredLoanReader
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * What is owed on a loan has one writer (ADR 0069 N9): only [LoanMovementService] moves a loan for
 * an act, and [LoanUpkeep] for what the days themselves bring (N7), so that nothing else of the
 * module can change a debt without its journal.
 */
class LoanLedgerRuleTests {
    @Test
    fun `only the movement service and the upkeep use what moves a loan`() {
        val writers = setOf(LoanMovementService::class.java.name, LoanUpkeep::class.java.name)

        // The reader only tells credit risk of a loan, and locks it for that (#625).
        assertEquals(
            writers + SecuredLoanReader::class.java.name,
            usersOf(LoanPositionStore::class.java),
        )
        assertEquals(
            writers + LoanInterestDays::class.java.name,
            usersOf(LoanLedgerPosting::class.java),
        )
    }

    /** Whoever keeps what a loan earned joins this list: it checks no permission. */
    @Test
    fun `only the upkeep and the suspension write what a loan earned`() {
        assertEquals(
            setOf(
                LoanToday::class.java,
                LoanUpkeep::class.java,
                LoanAccrualStops::class.java,
                // It only reads what a loan to be changed had earned (#615).
                LoanApplicationQuotes::class.java,
                // And it only reads the schedules, for what falls due next on a page of loans.
                LoanOverviewQueryService::class.java,
            ).map { it.name }
                .toSet(),
            usersOf(LoanEarningsStore::class.java),
        )
    }

    /** An opening batch's loans go past the movement service, in its own transaction (N17). */
    @Test
    fun `only the opening of a batch opens and undoes its loans`() {
        assertEquals(
            setOf(LoanOpeningDetail::class.java.name, LoanOpeningJudge::class.java.name),
            usersOf(LoanOpeningLedger::class.java),
        )
    }

    /** The classes that depend on [guarded], but for itself and what is declared beside it. */
    private fun usersOf(guarded: Class<*>): Set<String> =
        ProductionClasses.all
            .get(guarded)
            .directDependenciesToSelf
            .map { it.originClass.outermost() }
            .filterNot { it.isEquivalentTo(guarded) || it.isAssignableTo(guarded) }
            .map { it.name }
            .toSet()

    private fun JavaClass.outermost(): JavaClass =
        generateSequence(this) { it.enclosingClass.orElse(null) }.last()
}
