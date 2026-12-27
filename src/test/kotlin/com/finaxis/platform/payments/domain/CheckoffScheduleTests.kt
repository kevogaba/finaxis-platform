package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.ObligationType
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an employer receives, what its digest covers and which months are open (#575). */
class CheckoffScheduleTests {
    private val january = LocalDate.of(2027, 1, 1)
    private val heading = CheckoffFileHeading("SOC-7", january, "KES")

    @Test
    fun `a file holds one line for each person by payroll number`() {
        val layout =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.PAYROLL_NUMBER, "Staff"),
                        FileColumn(ColumnMeaning.MEMBER_NAME, "Name"),
                        FileColumn(ColumnMeaning.EMPLOYER_CODE, "Code"),
                        FileColumn(ColumnMeaning.PERIOD, "Month"),
                        FileColumn(ColumnMeaning.FIXED_TEXT, "Kind", text = "SACCO"),
                        FileColumn(ColumnMeaning.AMOUNT, "Amount"),
                    ),
            )

        assertEquals(
            "Staff,Name,Code,Month,Kind,Amount\r\n" +
                "0007,\"Otieno, Asha\",SOC-7,2027-01,SACCO,1500.50\r\n" +
                "120,Juma Ali,SOC-7,2027-01,SACCO,20.00\r\n",
            text(layout, line("120", "Juma Ali", "20"), line("0007", "Otieno, Asha", "1500.5")),
        )
    }

    @Test
    fun `a spreadsheet runs no name, and a payroll number is left as the employer wrote it`() {
        val layout =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.PAYROLL_NUMBER),
                        FileColumn(ColumnMeaning.MEMBER_NAME),
                        FileColumn(ColumnMeaning.AMOUNT),
                    ),
                hasHeader = false,
            )

        assertEquals("-12,'=1+1,5.00\r\n", text(layout, line("-12", "=1+1", "5")))
    }

    @Test
    fun `a file that cannot hold a name is not written`() {
        val layout =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.PAYROLL_NUMBER),
                        FileColumn(ColumnMeaning.MEMBER_NAME),
                        FileColumn(ColumnMeaning.AMOUNT),
                    ),
                encoding = FileEncoding.WINDOWS_1252,
            )

        assertNull(CheckoffFileWriter.write(layout, heading, listOf(line("1", "Łukasz", "5"))))
    }

    @Test
    fun `the digest ignores order and trailing zeros, and nothing else`() {
        val first = expected(UUID(0, 1), "100")
        val second = expected(UUID(0, 2), "50")
        val digest = CheckoffDigest.of(listOf(first, second))

        assertContentEquals(
            digest,
            CheckoffDigest.of(listOf(second, expected(UUID(0, 1), "100.000000"))),
        )
        val others =
            listOf(
                listOf(first),
                listOf(first, expected(UUID(0, 2), "50.01")),
                listOf(first, expected(UUID(0, 2), "50", overdue = "1")),
                listOf(first, expected(UUID(0, 2), "50", type = ObligationType.DEPOSIT)),
                listOf(first, expected(UUID(0, 2), "50", reference = "L-2")),
                listOf(first, CheckoffLine(UUID(0, 2), null, CheckoffExclusion.NOT_ACTIVE)),
            )
        others.forEach { assertFalse(digest.contentEquals(CheckoffDigest.of(it)), "$it") }
    }

    @Test
    fun `this month and the next can be opened, each from its first day`() {
        val today = LocalDate.of(2026, 12, 26)

        listOf(LocalDate.of(2026, 12, 1), january).forEach {
            assertTrue(CheckoffPeriods.isOpenable(it, today), "$it")
        }
        listOf(
            LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 12, 2),
            LocalDate.of(2027, 2, 1),
        ).forEach { assertFalse(CheckoffPeriods.isOpenable(it, today), "$it") }
    }

    @Test
    fun `a schedule states today, or the first day of a month to come`() {
        val today = LocalDate.of(2026, 12, 26)

        assertEquals(today, CheckoffPeriods.asOf(LocalDate.of(2026, 12, 1), today))
        assertEquals(january, CheckoffPeriods.asOf(january, today))
    }

    @Test
    fun `the text form of a line shows no person`() {
        assertEquals("CheckoffFileLine()", line("0007", "Asha", "5").toString())
    }

    private fun text(
        layout: FileLayout,
        vararg lines: CheckoffFileLine,
    ): String? = CheckoffFileWriter.write(layout, heading, lines.toList())?.decodeToString()

    private fun line(
        payrollNumber: String,
        name: String,
        amount: String,
    ) = CheckoffFileLine(payrollNumber, name, BigDecimal(amount))

    private fun expected(
        member: UUID,
        amount: String,
        overdue: String = "0",
        type: ObligationType = ObligationType.LOAN,
        reference: String = "L-1",
    ) = CheckoffLine(
        member,
        CheckoffExpectation(type, reference, BigDecimal(amount), BigDecimal(overdue)),
        null,
    )
}
