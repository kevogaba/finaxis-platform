package com.finaxis.platform.accounting.adapter.inbound.web

import com.finaxis.platform.accounting.application.reporting.TrialBalance
import com.finaxis.platform.accounting.application.reporting.TrialBalanceLine
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals

class TrialBalanceCsvTests {
    @Test
    fun `a text cell is formula-guarded and quoted`() {
        mapOf(
            "=SUM(A1)" to "'=SUM(A1)",
            "+1" to "'+1",
            "-1" to "'-1",
            "@x" to "'@x",
            "plain" to "plain",
            "a,b" to "\"a,b\"",
            "say \"hi\"" to "\"say \"\"hi\"\"\"",
            "=SUM(1,2)" to "\"'=SUM(1,2)\"",
        ).forEach { (raw, expected) -> assertEquals(expected, TrialBalanceCsv.cell(raw)) }
    }

    @Test
    fun `a tab or carriage return start is guarded and null is empty`() {
        assertEquals("\"'\r1\"", TrialBalanceCsv.cell("\r1"))
        assertEquals("'\t1", TrialBalanceCsv.cell("\t1"))
        assertEquals("", TrialBalanceCsv.cell(null))
        assertEquals("", TrialBalanceCsv.cell(""))
    }

    @Test
    fun `amounts are plain unrescaled strings and signed amounts are never quoted`() {
        val line =
            TrialBalanceLine(
                accountId = uuidV7(),
                accountCode = "1010",
                accountName = "Cash",
                accountClass = AccountClass.ASSET,
                openingSigned = BigDecimal("-0.0000001E+3"),
                debitMovement = BigDecimal("1E+3"),
                creditMovement = BigDecimal("0"),
                closingSigned = BigDecimal("-1.50"),
                accountCurrencyCode = "KES",
                accountCurrencyOpeningSigned = BigDecimal("-0.0000001E+3"),
                accountCurrencyDebitMovement = BigDecimal("1E+3"),
                accountCurrencyCreditMovement = BigDecimal("0"),
                accountCurrencyClosingSigned = BigDecimal("-1.50"),
            )
        val file =
            TrialBalanceCsv.render(
                TrialBalance(
                    functionalCurrencyCode = "KES",
                    organisationId = uuidV7(),
                    branchId = null,
                    fiscalPeriodId = null,
                    fromDate = LocalDate.of(2027, 1, 1),
                    toDate = LocalDate.of(2027, 1, 31),
                    lines = listOf(line),
                    totalDebit = BigDecimal.ZERO,
                    totalCredit = BigDecimal.ZERO,
                ),
            )

        val record = file.split("\r\n")[1].split(",")
        assertEquals("-0.0001", record[4])
        assertEquals("1000", record[5])
        assertEquals("0", record[6])
        assertEquals("-1.50", record[7])
        assertEquals("0", record[8])
        assertEquals("1.50", record[9])
    }

    @Test
    fun `the own-currency columns are appended after closing_credit, a foreign line fills them`() {
        val line =
            TrialBalanceLine(
                accountId = uuidV7(),
                accountCode = "1020",
                accountName = "USD nostro",
                accountClass = AccountClass.ASSET,
                openingSigned = BigDecimal("0"),
                debitMovement = BigDecimal("12950.000000"),
                creditMovement = BigDecimal("0"),
                closingSigned = BigDecimal("12950.000000"),
                accountCurrencyCode = "USD",
                accountCurrencyOpeningSigned = BigDecimal("0"),
                accountCurrencyDebitMovement = BigDecimal("100.000000"),
                accountCurrencyCreditMovement = BigDecimal("0"),
                accountCurrencyClosingSigned = BigDecimal("100.000000"),
            )
        val file =
            TrialBalanceCsv.render(
                TrialBalance(
                    functionalCurrencyCode = "KES",
                    organisationId = uuidV7(),
                    branchId = null,
                    fiscalPeriodId = null,
                    fromDate = LocalDate.of(2027, 1, 1),
                    toDate = LocalDate.of(2027, 1, 31),
                    lines = listOf(line),
                    totalDebit = BigDecimal("12950.000000"),
                    totalCredit = BigDecimal("12950.000000"),
                ),
            )

        val rows = file.split("\r\n")
        val header = rows[0].split(",")
        assertEquals(
            listOf(
                "closing_credit",
                "account_currency_code",
                "account_currency_opening_signed",
                "account_currency_debit_movement",
                "account_currency_credit_movement",
                "account_currency_closing_signed",
            ),
            header.drop(9),
        )
        assertEquals(15, header.size)
        val record = rows[1].split(",")
        assertEquals(listOf("USD", "0", "100.000000", "0", "100.000000"), record.drop(10))
    }
}
