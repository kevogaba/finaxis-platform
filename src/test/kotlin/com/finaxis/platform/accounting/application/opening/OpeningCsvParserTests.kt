package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.domain.PostingSide
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The CSV grammar of an opening batch's import (#520, R2): every row or none, never a cell. */
class OpeningCsvParserTests {
    private val header = OpeningCsvParser.HEADER

    @Test
    fun `a well formed file parses every row with its row number counting the header`() {
        val parsed =
            OpeningCsvParser.parse(
                "$header\n1000,,KES,DEBIT,100.50,,\n2100,HQ,KES,CREDIT,100.50,1,3\n",
            )
        assertTrue(parsed.problems.isEmpty())
        assertEquals(listOf(2, 3), parsed.rows.map { it.row })
        assertNull(parsed.rows[0].branchCode)
        assertEquals("HQ", parsed.rows[1].branchCode)
        assertEquals(PostingSide.CREDIT, parsed.rows[1].side)
        assertEquals(BigDecimal("100.50"), parsed.rows[0].amount)
        assertEquals(3, parsed.rows[1].subledgerItemCount)
    }

    @Test
    fun `a leading byte order mark, CRLF line endings and one trailing newline are accepted`() {
        val parsed = OpeningCsvParser.parse("\uFEFF$header\r\n1000,,KES,DEBIT,1,,\r\n")
        assertTrue(parsed.problems.isEmpty())
        assertEquals(1, parsed.rows.size)
    }

    @Test
    fun `a file that does not open with the exact header is refused as header invalid`() {
        val parsed = OpeningCsvParser.parse("account,branch\n1000,,KES,DEBIT,1,,\n")
        assertEquals(listOf(OpeningRowProblem(1, OpeningCsvParser.HEADER_INVALID)), parsed.problems)
        assertTrue(parsed.rows.isEmpty())
    }

    @Test
    fun `a double quote anywhere is refused as quote not supported`() {
        val parsed = OpeningCsvParser.parse("$header\n\"1000\",,KES,DEBIT,1,,\n")
        assertEquals(
            listOf(OpeningRowProblem(2, OpeningCsvParser.QUOTE_NOT_SUPPORTED)),
            parsed.problems,
        )
    }

    @Test
    fun `a row with the wrong cell count is refused as column count`() {
        val parsed = OpeningCsvParser.parse("$header\n1000,,KES,DEBIT,1,\n")
        assertEquals(listOf(OpeningRowProblem(2, OpeningCsvParser.COLUMN_COUNT)), parsed.problems)
    }

    @Test
    fun `a direction other than DEBIT or CREDIT is refused as direction invalid`() {
        val parsed = OpeningCsvParser.parse("$header\n1000,,KES,debit,1,,\n")
        assertEquals(
            listOf(OpeningRowProblem(2, OpeningCsvParser.DIRECTION_INVALID)),
            parsed.problems,
        )
    }

    @Test
    fun `a number outside the pattern is refused as number invalid`() {
        val cases =
            listOf(
                "1e3",
                "-1",
                "1.00000000001",
                "1.",
                ".5",
                "12345678901234567890",
            )
        cases.forEach { amount ->
            val parsed = OpeningCsvParser.parse("$header\n1000,,KES,DEBIT,$amount,,\n")
            assertEquals(
                listOf(OpeningRowProblem(2, OpeningCsvParser.NUMBER_INVALID)),
                parsed.problems,
                "amount $amount",
            )
        }
    }

    @Test
    fun `a zero subledger item count is refused as number invalid`() {
        val parsed = OpeningCsvParser.parse("$header\n2100,,KES,CREDIT,1,,0\n")
        assertEquals(listOf(OpeningRowProblem(2, OpeningCsvParser.NUMBER_INVALID)), parsed.problems)
    }

    @Test
    fun `every bad row is reported, in order, and no row is kept`() {
        val parsed =
            OpeningCsvParser.parse(
                "$header\n1000,,KES,DEBIT,1,,\n1000,,KES,SIDEWAYS,1,,\n1000,,KES,DEBIT,x,,\n",
            )
        assertEquals(
            listOf(3 to OpeningCsvParser.DIRECTION_INVALID, 4 to OpeningCsvParser.NUMBER_INVALID),
            parsed.problems.map { it.row to it.code },
        )
        assertEquals(listOf(2), parsed.rows.map { it.row })
    }

    @Test
    fun `the refusal detail names at most twenty rows and then counts the rest`() {
        val problems = (1..23).map { it to "number_invalid" }
        assertEquals(
            (1..20).joinToString(" ") { "Row $it: number_invalid." } + " and 3 more.",
            OpeningProblemDetail.of(problems),
        )
        assertEquals(
            "Row 4: account_unknown. Row 9: number_invalid.",
            OpeningProblemDetail.of(listOf(4 to "account_unknown", 9 to "number_invalid")),
        )
    }
}
