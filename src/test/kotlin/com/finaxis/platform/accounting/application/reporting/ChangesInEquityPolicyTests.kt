package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.reporting.StatementWorkedExample.Account
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The changes in equity over the worked example of #526. */
class ChangesInEquityPolicyTests {
    @Test
    fun `the first year closes into retained earnings and keeps issues as other movements`() {
        val figures = figures(StatementWorkedExample.movements2027)

        // opening, surplus, year-end close, appropriation, other, closing
        assertEquals(
            mapOf(
                "SHARE_CAPITAL" to listOf(1200, 0, 0, 0, 250, 1450),
                "GRANTS_DONATIONS" to listOf(0, 0, 0, 0, 500, 500),
                "STATUTORY_RESERVE" to listOf(0, 0, 0, 0, 0, 0),
                "RETAINED_EARNINGS" to listOf(750, 0, 690, 0, 0, 1440),
            ).mapValues { entry -> entry.value.map { it.toString() } },
            figures.components.associate { it.lineCode to text(it.rows) },
        )
        assertEquals(listOf("50", "640", "-690", "0", "0", "0"), text(figures.unclosedEarnings))
        assertEquals(listOf("2000", "640", "0", "0", "750", "3390"), text(figures.total))
        assertTrue(figures.reconciled)
    }

    @Test
    fun `the appropriation moves equity between columns and totals nil`() {
        val figures = figures(StatementWorkedExample.movements2028)

        assertEquals(
            mapOf(
                "SHARE_CAPITAL" to listOf(1450, 0, 0, 0, 0, 1450),
                "GRANTS_DONATIONS" to listOf(500, 0, 0, 52, 0, 552),
                "STATUTORY_RESERVE" to listOf(0, 0, 0, 138, 0, 138),
                "RETAINED_EARNINGS" to listOf(1440, 0, 0, -190, 0, 1250),
            ).mapValues { entry -> entry.value.map { it.toString() } },
            figures.components.associate { it.lineCode to text(it.rows) },
        )
        assertEquals(listOf("0", "400", "0", "0", "0", "400"), text(figures.unclosedEarnings))
        assertEquals(listOf("3390", "400", "0", "0", "0", "3790"), text(figures.total))
        assertTrue(figures.reconciled)
    }

    @Test
    fun `an equity account that has no component breaks the tie-out`() {
        val figures =
            ChangesInEquityPolicy.figures(
                StatementWorkedExample.movements2027,
                StatementWorkedExample.equityLines,
                StatementWorkedExample.equityLineOf - Account.SHARES.id,
            )

        assertFalse(figures.reconciled)
    }

    private fun figures(ledger: WindowLedger) =
        ChangesInEquityPolicy.figures(
            ledger,
            StatementWorkedExample.equityLines,
            StatementWorkedExample.equityLineOf,
        )

    private fun text(rows: EquityRows) =
        listOf(
            rows.opening,
            rows.surplus,
            rows.yearEndClose,
            rows.appropriation,
            rows.otherMovements,
            rows.closing,
        ).map { it.stripTrailingZeros().toPlainString() }
}
