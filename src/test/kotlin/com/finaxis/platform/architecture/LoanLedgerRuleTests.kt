package com.finaxis.platform.architecture

import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.LoanPositionStore
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * What is owed on a loan has one writer (ADR 0069 N9): only [LoanMovementService] moves a loan or
 * posts for one, so that no other act of the module can change a debt without its journal.
 */
class LoanLedgerRuleTests {
    @Test
    fun `only the movement service uses what moves a loan`() {
        val writer = setOf(LoanMovementService::class.java.name)

        assertEquals(writer, usersOf(LoanPositionStore::class.java))
        assertEquals(writer, usersOf(LoanLedgerPosting::class.java))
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
