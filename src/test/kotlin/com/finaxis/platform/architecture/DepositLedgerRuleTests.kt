package com.finaxis.platform.architecture

import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.DepositPositionStore
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A deposit balance has one writer (ADR 0068 D5): only [DepositMovementService] moves an account or
 * posts for one, so that no other act of the module can change a balance without its journal.
 */
class DepositLedgerRuleTests {
    @Test
    fun `only the movement service uses what moves a balance`() {
        val movements = setOf(DepositMovementService::class.java.name)

        assertEquals(movements, usersOf(DepositLedgerPosting::class.java))
        assertEquals(movements, usersOf(DepositPositionStore::class.java))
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
