package com.finaxis.platform.architecture

import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.DepositPositionStore
import com.finaxis.platform.deposits.application.interest.EarnedInterestStore
import com.finaxis.platform.deposits.application.interest.InterestAccruals
import com.finaxis.platform.deposits.application.interest.InterestLedgerPosting
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.opening.BosaOpeningDetail
import com.finaxis.platform.deposits.application.opening.DepositOpeningDetail
import com.finaxis.platform.deposits.application.opening.DepositOpeningService
import com.finaxis.platform.deposits.application.opening.DepositOpeningStore
import com.finaxis.platform.deposits.application.opening.SavingsInterestOpeningDetail
import com.finaxis.platform.deposits.application.opening.SavingsOpeningDetail
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A deposit balance has one writer (ADR 0068 D5): only [DepositMovementService] moves an account or
 * posts for one, so that no other act of the module can change a balance without its journal. An
 * opening batch moves balances under accounting's own journals (N14), and the interest of a whole
 * product and branch is added in one act (N5).
 */
class DepositLedgerRuleTests {
    @Test
    fun `only the movement service uses what moves a balance`() {
        val movements = setOf(DepositMovementService::class.java.name)

        assertEquals(movements, usersOf(DepositLedgerPosting::class.java))
        assertEquals(movements, usersOf(DepositPositionStore::class.java))
    }

    @Test
    fun `only the opening services use what opens the accounts of a batch`() {
        val opening =
            setOf(
                DepositOpeningService::class.java.name,
                DepositOpeningDetail::class.java.name,
                BosaOpeningDetail::class.java.name,
                SavingsOpeningDetail::class.java.name,
                SavingsInterestOpeningDetail::class.java.name,
            )

        assertEquals(opening, usersOf(DepositOpeningStore::class.java))
    }

    @Test
    fun `only the interest services use what accounts earn and what posts it`() {
        val interest =
            setOf(InterestAccruals::class.java.name, InterestPayments::class.java.name)

        assertEquals(interest, usersOf(EarnedInterestStore::class.java))
        assertEquals(interest, usersOf(InterestLedgerPosting::class.java))
    }

    /** The classes that depend on [guarded], but for itself and what is declared beside it. */
    private fun usersOf(guarded: Class<*>): Set<String> =
        ProductionClasses.all
            .get(guarded)
            .directDependenciesToSelf
            .map { it.originClass.outermost() }
            .filterNot { it.isEquivalentTo(guarded) || it.isAssignableTo(guarded) }
            .map { it.name }
            .filterNot { it == "$ACCOUNTS.DepositJournalReversals" }
            .toSet()

    private fun JavaClass.outermost(): JavaClass =
        generateSequence(this) { it.enclosingClass.orElse(null) }.last()

    private companion object {
        const val ACCOUNTS = "com.finaxis.platform.deposits.application.account"
    }
}
