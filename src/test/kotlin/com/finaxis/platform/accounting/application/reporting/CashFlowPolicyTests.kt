package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqStatementMovementQueries
import com.finaxis.platform.accounting.application.reporting.StatementWorkedExample.Account
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.JournalEntryType
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The indirect cash flow over the worked example of #526. */
class CashFlowPolicyTests {
    @Test
    fun `each entry type states its movement class`() {
        assertEquals(
            mapOf(
                JournalEntryType.STANDARD to null,
                JournalEntryType.MANUAL to null,
                JournalEntryType.REVERSAL to null,
                JournalEntryType.REVALUATION to MovementClass.REVALUATION,
                JournalEntryType.CLOSING to MovementClass.CLOSING,
                JournalEntryType.OPENING to MovementClass.OPENING,
                JournalEntryType.APPROPRIATION to MovementClass.APPROPRIATION,
                JournalEntryType.ACCRUAL to null,
            ),
            JournalEntryType.entries.associateWith(JooqStatementMovementQueries::classOf),
        )
    }

    @Test
    fun `the first year counts the opening as the opening position`() {
        val figures = figures(StatementWorkedExample.movements2027)

        assertAmounts(
            listOf(690, 50, 640, -100, 400, -200, 1750, 300, 1000, 2250, 3250),
            figures,
        )
        assertEquals(
            mapOf(
                "DEPRECIATION" to "60",
                "LOANS_TO_MEMBERS" to "-700",
                "MEMBER_DEPOSITS" to "500",
            ),
            lines(figures.operating),
        )
        assertEquals(mapOf("PROPERTY_EQUIPMENT" to "-200"), lines(figures.investing))
        assertEquals(
            mapOf(
                "BORROWINGS" to "1000",
                "SHARE_CAPITAL" to "250",
                "GRANTS_OTHER_CAPITAL" to "500",
                "RESERVES_RETAINED" to "0",
            ),
            lines(figures.financing),
        )
        assertTrue(figures.reconciled)
    }

    @Test
    fun `an appropriation is outside the cash flow`() {
        val figures = figures(StatementWorkedExample.movements2028)

        assertAmounts(listOf(400, 0, 400, 0, 300, 0, 0, 0, 3250, 300, 3550), figures)
        assertEquals("-100", lines(figures.operating)["MEMBER_DEPOSITS"])
        assertEquals("0", lines(figures.financing)["GRANTS_OTHER_CAPITAL"])
        assertTrue(figures.reconciled)
    }

    @Test
    fun `a window with no activity is nil and ties`() {
        val quiet = StatementWorkedExample.movements2027.after
        val figures =
            figures(WindowLedger(StatementWorkedExample.classes, quiet, quiet, emptyMap()))

        assertAmounts(listOf(0, 0, 0, 0, 0, 0, 0, 0, 3250, 0, 3250), figures)
        assertTrue(figures.reconciled)
    }

    @Test
    fun `a loss is a negative surplus and a liability on the cash line lowers cash`() {
        // An overdraft of 70 pays an expense of 70: the liability sits on the cash line.
        val classes = StatementWorkedExample.classes
        val after =
            mapOf(
                Account.EXPENSE.id to BigDecimal("70"),
                Account.BORROWING.id to BigDecimal("-70"),
            )
        val overdraft =
            CashFlowPolicy.figures(
                WindowLedger(classes, emptyMap(), after, emptyMap()),
                StatementWorkedExample.cashFlowLines,
                StatementWorkedExample.cashFlowLineOf +
                    (
                        Account.BORROWING.id to
                            StatementWorkedExample.cashFlowLines
                                .single { it.section == CashFlowSection.CASH }
                                .id
                    ),
            )

        assertAmounts(listOf(-70, 0, -70, 0, -70, 0, 0, 0, 0, -70, -70), overdraft)
        assertTrue(overdraft.reconciled)
    }

    @Test
    fun `an account that has no line breaks the tie-out`() {
        val figures =
            CashFlowPolicy.figures(
                StatementWorkedExample.movements2027,
                StatementWorkedExample.cashFlowLines,
                StatementWorkedExample.cashFlowLineOf - Account.LOANS.id,
            )

        assertFalse(figures.reconciled)
    }

    private fun figures(ledger: WindowLedger) =
        CashFlowPolicy.figures(
            ledger,
            StatementWorkedExample.cashFlowLines,
            StatementWorkedExample.cashFlowLineOf,
        )

    private fun lines(section: CashFlowSectionFigures) =
        section.lines.associate { it.lineCode to it.amount.stripTrailingZeros().toPlainString() }

    /**
     * Net income, opened earnings, net surplus, unrealised, operating, investing, financing,
     * exchange effect, opening cash, net change and closing cash, in that order.
     */
    private fun assertAmounts(
        expected: List<Int>,
        figures: CashFlowFigures,
    ) = assertEquals(
        expected.map { it.toString() },
        listOf(
            figures.netIncome,
            figures.openedEarnings,
            figures.netSurplus,
            figures.unrealisedExchangeDifferences,
            figures.operating.total,
            figures.investing.total,
            figures.financing.total,
            figures.exchangeEffectOnCash,
            figures.openingCash,
            figures.netChangeInCash,
            figures.closingCash,
        ).map { it.stripTrailingZeros().toPlainString() },
    )
}
