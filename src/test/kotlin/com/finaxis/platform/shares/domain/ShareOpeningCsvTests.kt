package com.finaxis.platform.shares.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What an opening-shares file may look like (#563). */
class ShareOpeningCsvTests {
    @Test
    fun `reads what a spreadsheet saves`() {
        val content =
            ShareOpeningCsv.read(
                "\uFEFF$HEADER\r\nM-1, ORD ,1500.50,14-02-2019\r\nM-2,ORD,0,\r\n,,,\r\n",
            )

        assertEquals(emptyList(), content.problems)
        assertEquals(
            listOf(
                ShareOpeningRow(2, "M-1", "ORD", BigDecimal("1500.50"), LocalDate.of(2019, 2, 14)),
                ShareOpeningRow(3, "M-2", "ORD", BigDecimal("0"), null),
            ),
            content.rows,
        )
        assertFalse("M-1" in content.rows.first().toString())
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "M-1,ORD,10|column_count",
            "M-1,ORD,10,,|column_count",
            ",ORD,10,|value_missing",
            "M-1,,10,|value_missing",
            "M-1,ORD,,|amount_invalid",
            "M-1,ORD,-10,|amount_invalid",
            "M-1,ORD,1e3,|amount_invalid",
            "M-1,ORD,10,2019-02-14|date_invalid",
            "M-1,ORD,10,30-02-2019|date_invalid",
            "\"M-1\",ORD,10,|quote_not_supported",
        ],
    )
    fun `names the row and the rule it breaks, and reads the others`(
        line: String,
        code: String,
    ) {
        val content = ShareOpeningCsv.read("$HEADER\nM-9,ORD,5,\n$line")

        assertEquals(listOf(ShareRowProblem(3, code)), content.problems)
        assertEquals(listOf(2), content.rows.map { it.row })
    }

    @Test
    fun `refuses a file that is not one`() {
        fun problems(csv: String) = ShareOpeningCsv.read(csv).problems

        assertEquals(listOf(ShareRowProblem(1, "header_invalid")), problems("M-1,ORD,10,"))
        assertEquals(listOf(ShareRowProblem(1, "no_rows")), problems("$HEADER\n,,,\n"))
        val rows = (0..ShareOpeningCsv.MAX_ROWS).joinToString("\n") { "M-$it,ORD,10," }
        assertEquals(listOf(ShareRowProblem(1, "too_many_rows")), problems("$HEADER\n$rows"))
    }

    private companion object {
        const val HEADER = ShareOpeningCsv.HEADER
    }
}
