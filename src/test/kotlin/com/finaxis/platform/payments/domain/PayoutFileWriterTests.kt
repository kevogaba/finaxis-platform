package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What a bank or provider receives (#572): the profile's columns, in its order and its marks. */
class PayoutFileWriterTests {
    @Test
    fun `a file holds the columns of its profile in their order`() {
        val layout =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.SEQUENCE, "No"),
                        FileColumn(ColumnMeaning.BENEFICIARY_NAME, "Name"),
                        FileColumn(ColumnMeaning.BANK_CODE, "Bank"),
                        FileColumn(ColumnMeaning.BRANCH_CODE, "Branch"),
                        FileColumn(ColumnMeaning.ACCOUNT, "Account"),
                        FileColumn(ColumnMeaning.AMOUNT, "Amount"),
                        FileColumn(ColumnMeaning.REFERENCE, "Reference"),
                        FileColumn(ColumnMeaning.PURPOSE, "Details"),
                        FileColumn(ColumnMeaning.FIXED_TEXT, "Currency", text = "KES"),
                    ),
            )

        assertEquals(
            "No,Name,Bank,Branch,Account,Amount,Reference,Details,Currency\r\n" +
                "1,\"Wanjiru, Asha\",01,,0011223344,1500.50,P00000001,Payout P00000001,KES\r\n" +
                "2,Juma Ali,68,002,99887766,20.00,P00000002,Payout P00000002,KES\r\n",
            text(
                layout,
                line("P00000001", "1500.5", "Wanjiru, Asha", "0011223344", "01"),
                line("P00000002", "20", "Juma Ali", "99887766", "68", "002"),
            ),
        )
    }

    @Test
    fun `a phone number goes without its plus and an amount with the profile's own marks`() {
        val layout =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.ACCOUNT),
                        FileColumn(ColumnMeaning.AMOUNT),
                        FileColumn(ColumnMeaning.REFERENCE),
                    ),
                delimiter = FileDelimiter.SEMICOLON,
                hasHeader = false,
                decimalSeparator = ",",
            )

        assertEquals(
            "254712345678;1500,50;P00000001\r\n",
            text(layout, line("P00000001", "1500.500000", "Asha", "+254712345678")),
        )
    }

    @Test
    fun `an amount never has more decimals than its currency`() {
        val file = PayoutFileWriter.write(SMALL, listOf(line("P1", "1500.000000", "A", "1")), "UGX")

        assertEquals("A,1500\r\n", file?.toString(Charsets.UTF_8))
    }

    @Test
    fun `a quote in a name is doubled`() {
        assertEquals(
            "\"Asha \"\"Mama\"\" Njeri\",1.00\r\n",
            text(SMALL, line("P1", "1", "Asha \"Mama\" Njeri", "1")),
        )
    }

    @Test
    fun `a name the character set cannot hold makes no file`() {
        val windows = SMALL.copy(encoding = FileEncoding.WINDOWS_1252)

        val file = PayoutFileWriter.write(windows, listOf(line("P1", "1", "Zoë", "1")), "KES")
        assertEquals(
            "Zoë,1.00\r\n",
            assertNotNull(file).toString(Charset.forName("windows-1252")),
        )
        val unencodable = listOf(line("P1", "1", "Ĩrũngũ", "1"))
        assertNull(PayoutFileWriter.write(windows, unencodable, "KES"))
    }

    private fun text(
        layout: FileLayout,
        vararg lines: PayoutFileLine,
    ): String? = PayoutFileWriter.write(layout, lines.toList(), "KES")?.toString(Charsets.UTF_8)

    @Suppress("LongParameterList") // The fields of one payout line.
    private fun line(
        number: String,
        amount: String,
        name: String,
        account: String,
        bank: String? = null,
        branch: String? = null,
    ) = PayoutFileLine(
        number,
        PayoutBeneficiary(name, account, bank, branch),
        BigDecimal(amount),
    )

    private companion object {
        val SMALL =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.BENEFICIARY_NAME),
                        FileColumn(ColumnMeaning.AMOUNT),
                    ),
                hasHeader = false,
            )
    }
}
