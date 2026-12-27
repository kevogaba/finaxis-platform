package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What an employer's file says, and how it differs from what it was asked (#581). */
class CheckoffRemittanceTests {
    private val layout =
        FileLayout(
            columns =
                listOf(
                    FileColumn(ColumnMeaning.PAYROLL_NUMBER, header = "Staff No"),
                    FileColumn(ColumnMeaning.MEMBER_NAME, header = "Name"),
                    FileColumn(ColumnMeaning.AMOUNT, header = "Deducted"),
                ),
            groupSeparator = ",",
        )

    @Test
    fun `reads each person and what was deducted`() {
        val reading =
            read("Staff No,Name,Deducted", "P/1,Asha,\"1,500.00\"", " p2 ,Juma,", "P3,Neema,0")

        assertEquals(emptyList(), reading.findings)
        assertEquals(
            listOf(
                RemittedLine(2, "P/1", BigDecimal("1500.00")),
                RemittedLine(3, "P2", BigDecimal("0.00")),
                RemittedLine(4, "P3", BigDecimal("0.00")),
            ),
            reading.lines,
        )
        assertFalse("P/1" in reading.lines.first().toString())
    }

    @Test
    fun `refuses the whole file for what is wrong in it`() {
        val reading =
            read("Staff No,Name,Deducted", "P1,A,10", ",B,10", "P3,C,-1", "P4,D,ten", "P5,E,1.005")

        assertEquals(emptyList(), reading.lines)
        assertEquals(
            listOf(
                StatementFinding(3, StatementFindingCode.PAYROLL_NUMBER_INVALID),
                StatementFinding(4, StatementFindingCode.AMOUNT_INVALID),
                StatementFinding(5, StatementFindingCode.AMOUNT_INVALID),
                StatementFinding(6, StatementFindingCode.AMOUNT_INVALID),
            ),
            reading.findings,
        )
    }

    @Test
    fun `refuses a file that lacks a column or in which nothing was deducted`() {
        assertEquals(
            listOf(StatementFinding(1, StatementFindingCode.COLUMN_MISSING)),
            read("Staff No,Name", "P1,A").findings,
        )
        assertEquals(
            listOf(StatementFinding(0, StatementFindingCode.NOTHING_DEDUCTED)),
            read("Staff No,Name,Deducted", "P1,A,0").findings,
        )
    }

    @Test
    fun `reads the one file of a society of 98,000 members, and not a file without end`() {
        val people = { count: Int ->
            arrayOf("Staff No,Name,Deducted") + Array(count) { "P$it,A,10" }
        }

        assertEquals(98_000, read(*people(98_000)).lines.size)
        assertEquals(
            listOf(StatementFinding(0, StatementFindingCode.TOO_MANY_LINES)),
            read(*people(150_001)).findings,
        )
    }

    @Test
    fun `tells every kind of difference apart`() {
        val exact = UUID.randomUUID()
        val short = UUID.randomUUID()
        val more = UUID.randomUUID()
        val stopped = UUID.randomUUID()
        val missing = UUID.randomUUID()
        val left = UUID.randomUUID()
        val staff =
            mapOf("P1" to exact, "P2" to short, "P3" to more, "P4" to stopped, "P6" to left)
                .mapValues { (_, member) -> CheckoffStaff(member, left = member == left) }
        val expected =
            listOf(exact, short, more, stopped, missing).associateWith { BigDecimal("100") }

        val matched =
            CheckoffMatching.match(
                listOf(
                    RemittedLine(2, "P1", BigDecimal("60")),
                    RemittedLine(3, "P2", BigDecimal("90")),
                    RemittedLine(4, "P3", BigDecimal("110")),
                    RemittedLine(5, "P4", BigDecimal.ZERO),
                    RemittedLine(6, "P6", BigDecimal("20")),
                    RemittedLine(7, "P9", BigDecimal("30")),
                    RemittedLine(8, "P1", BigDecimal("40")),
                ),
                staff,
                expected,
            )

        assertEquals(
            listOf(
                Triple(2, exact, CheckoffVariance.NONE),
                Triple(3, short, CheckoffVariance.SHORT),
                Triple(4, more, CheckoffVariance.EXCESS),
                Triple(5, stopped, CheckoffVariance.STOPPED),
                Triple(6, left, CheckoffVariance.LEFT_EMPLOYMENT),
                Triple(7, null, CheckoffVariance.UNKNOWN),
                Triple(null, missing, CheckoffVariance.STOPPED),
            ),
            matched.map { Triple(it.lineNumber, it.memberId, it.variance) },
        )
        assertEquals(BigDecimal("100"), matched.first().amount)
        assertEquals(listOf("P9"), matched.mapNotNull { it.payrollNumber })
    }

    @Test
    fun `an unpaid part changes the difference, but not who the person is`() {
        val hundred = BigDecimal("100")
        val ninety = BigDecimal("90")

        assertEquals(
            listOf(
                CheckoffVariance.SHORT,
                CheckoffVariance.STOPPED,
                CheckoffVariance.NONE,
                CheckoffVariance.LEFT_EMPLOYMENT,
                CheckoffVariance.UNKNOWN,
            ),
            listOf(
                CheckoffVariance.NONE.credited(hundred, ninety),
                CheckoffVariance.NONE.credited(hundred, BigDecimal.ZERO),
                CheckoffVariance.EXCESS.credited(hundred, BigDecimal("100.00")),
                CheckoffVariance.LEFT_EMPLOYMENT.credited(hundred, ninety),
                CheckoffVariance.UNKNOWN.credited(BigDecimal.ZERO, ninety),
            ),
        )
    }

    private fun read(vararg lines: String) =
        CheckoffRemittanceReader.read(
            lines.joinToString("\n").toByteArray(),
            layout,
            "TZS",
        )
}
