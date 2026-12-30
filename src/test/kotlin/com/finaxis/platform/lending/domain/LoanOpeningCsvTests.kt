package com.finaxis.platform.lending.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The file of the loans that ran in the old books (#618, ADR 0069 N17). */
class LoanOpeningCsvTests {
    @Test
    fun `the header names every column in its order`() {
        assertEquals(
            "member_number,product_code,old_loan_number,paid_out_on,original_principal," +
                "principal,accrued_interest,fees,penalties,principal_overdue,interest_overdue," +
                "overdue_since,annual_rate,instalments_left,next_due_on,times_restructured," +
                "pledged_amount",
            LoanOpeningCsv.HEADER,
        )
    }

    @Test
    fun `a row is read by its columns, and an empty amount or count is zero`() {
        val (late, plain) =
            read(
                "M-1, DEV ,LN 1,30-11-2092,12000,8000.5,70,25,10,1000,40,30-04-2093,12.5,7," +
                    "30-06-2093,1,400",
                ",,,,,,,,,,,,,,,,",
                PLAIN,
            ).rows

        assertEquals(listOf(2, 4), listOf(late.row, plain.row))
        assertEquals("DEV", late.text(LoanOpeningColumn.PRODUCT_CODE))
        assertEquals(BigDecimal("8000.5"), late.number(LoanOpeningColumn.PRINCIPAL))
        assertEquals(LocalDate.of(2093, 4, 30), late.date(LoanOpeningColumn.OVERDUE_SINCE))
        assertEquals(7, late.count(LoanOpeningColumn.INSTALMENTS_LEFT))
        assertEquals(BigDecimal.ZERO, plain.number(LoanOpeningColumn.FEES))
        assertEquals(0, plain.count(LoanOpeningColumn.TIMES_RESTRUCTURED))
        assertNull(plain.date(LoanOpeningColumn.OVERDUE_SINCE))
        assertFalse("M-1" in late.toString())
    }

    @Test
    fun `a spreadsheet's mark and line endings are accepted`() {
        val content = LoanOpeningCsv.read("\uFEFF${LoanOpeningCsv.HEADER}\r\n$PLAIN\r\n")

        assertEquals(1 to 0, content.rows.size to content.problems.size)
    }

    @Test
    fun `a row at fault says which rule it broke`() {
        mapOf(
            PLAIN.replace("LN-1", "\"LN-1\"") to "quote_not_supported",
            "$PLAIN,1" to "column_count",
            PLAIN.replace("M-1", "") to "value_missing",
            PLAIN.replace("LN-1", "#1") to "old_number_invalid",
            PLAIN.replace("30-11-2092", "31-11-2092") to "date_invalid",
            PLAIN.replace("8000", "-1") to "amount_invalid",
            PLAIN.replace(",12,", ",twelve,") to "rate_invalid",
            PLAIN.replace(",7,", ",7.5,") to "count_invalid",
        ).forEach { (row, code) -> assertEquals(code, read(row).problems.single().code, row) }
    }

    @Test
    fun `a file of the wrong kind is refused whole`() {
        val many = Array(LoanOpeningCsv.MAX_ROWS + 1) { PLAIN }

        assertEquals(
            listOf("header_invalid", "no_rows", "too_many_rows"),
            listOf(LoanOpeningCsv.read("member_number"), read(), read(*many))
                .map { it.problems.single().code },
        )
    }

    private fun read(vararg rows: String) =
        LoanOpeningCsv.read((listOf(LoanOpeningCsv.HEADER) + rows).joinToString("\n"))

    private companion object {
        const val PLAIN = "M-1,DEV,LN-1,30-11-2092,12000,8000,,,,,,,12,7,30-06-2093,,"
    }
}
