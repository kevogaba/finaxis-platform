package com.finaxis.platform.accounting.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Which scheme applies to which class (ADR 0061 B6), all fifteen pairs: cash flow to the balance
 * sheet classes, the equity components to equity alone, return lines to every class.
 */
class ClassificationSchemeTests {
    @Test
    fun `each scheme applies to exactly the classes of B6`() {
        val expected =
            mapOf(
                ClassificationScheme.CASH_FLOW to
                    setOf(AccountClass.ASSET, AccountClass.LIABILITY, AccountClass.EQUITY),
                ClassificationScheme.EQUITY_COMPONENT to setOf(AccountClass.EQUITY),
                ClassificationScheme.RETURN_LINE to AccountClass.entries.toSet(),
            )

        ClassificationScheme.entries.forEach { scheme ->
            AccountClass.entries.forEach { accountClass ->
                assertEquals(
                    accountClass in expected.getValue(scheme),
                    scheme.appliesTo(accountClass),
                    "$scheme on $accountClass",
                )
            }
        }
    }

    @Test
    fun `a whole-set replacement is the added, the moved and the removed keys`() {
        val kept = classification(ClassificationScheme.CASH_FLOW, "CASH_FLOW")
        val moved = classification(ClassificationScheme.RETURN_LINE, "F1")
        val gone = classification(ClassificationScheme.RETURN_LINE, "F2")
        val new = classification(ClassificationScheme.EQUITY_COMPONENT, "EQUITY_COMPONENT")
        val movedTo = moved.copy(reportingLineId = java.util.UUID.randomUUID())

        val changes =
            ClassificationChanges.between(listOf(kept, moved, gone), listOf(kept, movedTo, new))

        assertEquals(listOf(new), changes.added)
        assertEquals(listOf(moved to movedTo), changes.modified)
        assertEquals(listOf(gone), changes.deleted)
        assertEquals(false, changes.isEmpty)
        assertEquals(true, ClassificationChanges.between(listOf(kept), listOf(kept)).isEmpty)
    }

    private fun classification(
        scheme: ClassificationScheme,
        statementCode: String,
    ) = AccountClassification(scheme, statementCode, java.util.UUID.randomUUID())
}
