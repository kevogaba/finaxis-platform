package com.finaxis.platform.deposits.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The file of what members' accounts held (#601, ADR 0068 N14). */
class DepositOpeningCsvTests {
    @Test
    fun `each family has a header of its own`() {
        assertEquals("member_number,product_code,amount,monthly_amount", header(BosaPolicy))
        assertEquals(
            "member_number,product_code,old_account_number,amount,last_activity_on," +
                "accrued_interest,rate_percent,placed_on,matures_on,instruction",
            header(SavingsPolicy),
        )
    }

    @Test
    fun `a row is read by its columns, and an empty cell is nothing`() {
        val (plain, fixed) =
            read(
                SavingsPolicy,
                "M-1, SAV ,A-1,10.50,,,,,,",
                ",,,,,,,,,",
                "M-1,FIX,A-2,100,,2.25,10.5,01-02-2093,01-08-2093,ROLL_ALL",
            ).rows

        assertEquals(listOf(2, 4), listOf(plain.row, fixed.row))
        assertEquals("SAV", plain.text(OpeningColumn.PRODUCT_CODE))
        assertNull(plain.date(OpeningColumn.LAST_ACTIVITY_ON))
        assertNull(plain.number(OpeningColumn.MONTHLY_AMOUNT))
        assertEquals(BigDecimal("2.25"), fixed.number(OpeningColumn.ACCRUED_INTEREST))
        assertEquals(LocalDate.of(2093, 8, 1), fixed.date(OpeningColumn.MATURES_ON))
        assertEquals("ROLL_ALL", fixed.text(OpeningColumn.INSTRUCTION))
        assertFalse("M-1" in fixed.toString())
    }

    @Test
    fun `a spreadsheet's mark and line endings are accepted`() {
        val csv = "\uFEFF${header(BosaPolicy)}\r\nM-1,DEP,10,\r\n"

        val content = DepositOpeningCsv.read(BosaPolicy.openingColumns, csv)

        assertEquals(1 to 0, content.rows.size to content.problems.size)
    }

    @Test
    fun `a row at fault says which rule it broke`() {
        mapOf(
            "\"M-1\",DEP,10," to "quote_not_supported",
            "M-1,DEP,10" to "column_count",
            ",DEP,10," to "value_missing",
            "M-1,DEP,," to "value_missing",
            "M-1,DEP,-1," to "amount_invalid",
            "M-1,DEP,10,ten" to "amount_invalid",
        ).forEach { (row, code) -> assertEquals(code, problem(BosaPolicy, row), row) }
        mapOf(
            "M-1,SAV,#1,10,,,,,," to "old_number_invalid",
            "M-1,SAV,A-1,10,31-02-2093,,,,," to "date_invalid",
            "M-1,FIX,A-1,10,,,ten,,," to "rate_invalid",
            "M-1,FIX,A-1,10,,,,,,KEEP" to "instruction_invalid",
        ).forEach { (row, code) -> assertEquals(code, problem(SavingsPolicy, row), row) }
    }

    @Test
    fun `a file of the wrong kind is refused whole`() {
        val columns = BosaPolicy.openingColumns
        val many = List(DepositOpeningCsv.MAX_ROWS + 1) { "M-1,DEP,10," }.toTypedArray()

        assertEquals(
            listOf("header_invalid", "no_rows", "too_many_rows"),
            listOf(
                DepositOpeningCsv.read(columns, header(SavingsPolicy)),
                DepositOpeningCsv.read(columns, header(BosaPolicy)),
                read(BosaPolicy, *many),
            ).map { it.problems.single().code },
        )
    }

    private fun header(policy: FamilyPolicy) = DepositOpeningCsv.header(policy.openingColumns)

    private fun read(
        policy: FamilyPolicy,
        vararg rows: String,
    ) = DepositOpeningCsv.read(
        policy.openingColumns,
        (listOf(header(policy)) + rows).joinToString("\n"),
    )

    private fun problem(
        policy: FamilyPolicy,
        row: String,
    ) = read(policy, row).problems.single().code
}
