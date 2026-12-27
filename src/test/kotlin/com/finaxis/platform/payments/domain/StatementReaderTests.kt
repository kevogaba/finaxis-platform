package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.charset.Charset
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class StatementReaderTests {
    @Test
    fun `a statement with a column for each side is read around its heading and totals`() {
        val reading =
            csv(
                TWO_COLUMNS,
                """
                ACME STATEMENT
                "Period: 1 to 3 December
                Receipt,Completed,Details,Status,In,Out,Balance,Account
                R1,01/12/2026 08:15:00,"Pay bill from
                JANE ""J"" DOE",Completed,"1,500.00",,"1,500.00", sac 0001
                R1,01/12/2026 08:15:00,Charge,Completed,,-15.00,"1,485.00",
                R2,02/12/2026 10:00:00,Failed one,Declined,700.00,,"1,485.00",
                R3,03/12/2026 10:00:00,Sent,Completed,,200.00,"1,285.00",

                Total,,,,"1,500.00",215.00,,

                """.trimIndent(),
            )

        assertEquals(emptyList(), reading.findings)
        assertEquals(
            listOf(
                key("2026-12-01", StatementDirection.IN, "1500.00", "R1"),
                key("2026-12-01", StatementDirection.OUT, "15.00", "R1"),
                key("2026-12-03", StatementDirection.OUT, "200.00", "R3"),
            ),
            reading.entries.map { it.key },
        )
        assertEquals(listOf(4, 6, 8), reading.entries.map { it.line })
        val first = reading.entries.first()
        assertEquals("Pay bill from JANE \"J\" DOE", first.text.details)
        assertEquals("SAC0001", first.text.memberNumber)
        assertEquals(LocalDate.parse("2026-12-01"), first.valueDate)
        assertEquals(BigDecimal("1285.00"), reading.closingBalance)
    }

    @Test
    fun `the closing balance of a newest-first statement is its first`() {
        val reading =
            csv(
                TWO_COLUMNS.copy(skipLines = 0, footerLines = 0),
                HEADER +
                    "R2,02/12/2026 10:00:00,b,Completed,,40.00,60.00,\n" +
                    "R1,01/12/2026 10:00:00,a,Completed,100.00,,100.00,\n",
            )

        assertEquals(BigDecimal("60.00"), reading.closingBalance)
    }

    @Test
    fun `a signed amount and a coded one tell the direction`() {
        val signed =
            FileLayout(
                columns =
                    placed(
                        ColumnMeaning.BOOKED_DATE,
                        ColumnMeaning.AMOUNT,
                        ColumnMeaning.REFERENCE,
                    ),
                delimiter = FileDelimiter.SEMICOLON,
                encoding = FileEncoding.WINDOWS_1252,
                hasHeader = false,
                dateFormat = "dd.MM.yyyy",
                decimalSeparator = ",",
                groupSeparator = " ",
                direction = AmountDirection.SIGNED,
            )
        val text = "01.12.2026;-1 234,50;caf\u00E9\n02.12.2026;2\u00A0000;\n"
        val coded =
            signed.copy(
                columns =
                    placed(
                        ColumnMeaning.BOOKED_DATE,
                        ColumnMeaning.AMOUNT,
                        ColumnMeaning.REFERENCE,
                        ColumnMeaning.DIRECTION,
                    ),
                direction = AmountDirection.CODE,
                inCodes = listOf("CR"),
                outCodes = listOf("DR"),
            )

        assertEquals(
            listOf(
                key("2026-12-01", StatementDirection.OUT, "1234.50", "CAF\u00C9"),
                key("2026-12-02", StatementDirection.IN, "2000.00", null),
            ),
            csv(signed, text, Charset.forName("windows-1252")).entries.map { it.key },
        )
        val reading = csv(coded, "01.12.2026;5;A;CR\n01.12.2026;6;B;DR\n01.12.2026;7;C;X\n")
        assertEquals(
            listOf(StatementFinding(3, StatementFindingCode.DIRECTION_INVALID)),
            reading.findings,
        )
        assertEquals(emptyList(), reading.entries)
    }

    @Test
    fun `equal lines are told apart by their order`() {
        val reading =
            csv(
                TWO_COLUMNS.copy(skipLines = 0, footerLines = 0),
                HEADER + "R1,01/12/2026 10:00:00,a,Completed,5,,,\n".repeat(3),
            )

        assertEquals(listOf(1, 2, 3), reading.entries.map { it.occurrence })
        assertNull(reading.closingBalance)
    }

    @Test
    fun `empty cells at the end of the last line are kept`() {
        val layout =
            TWO_COLUMNS.copy(skipLines = 0, footerLines = 0, delimiter = FileDelimiter.TAB)
        val text =
            (HEADER + "R1,01/12/2026 10:00:00,a,Completed,5,,,\n").replace(',', '\t')

        listOf("", "\n \t \r\n\n").forEach { end ->
            val reading = csv(layout, text + end)
            assertEquals(emptyList(), reading.findings)
            assertEquals(1, reading.entries.size)
        }
        val totals = csv(layout.copy(footerLines = 1), text + "\nTotal\t5\n\n")
        assertEquals(emptyList(), totals.findings)
        assertEquals(1, totals.entries.size)
    }

    @Test
    fun `a line without a status is not one of the accepted`() {
        val reading =
            csv(
                TWO_COLUMNS.copy(skipLines = 0, footerLines = 0),
                HEADER + "R1,01/12/2026 10:00:00,a,,5,,,\n",
            )

        assertEquals(StatementReading(emptyList(), null, emptyList()), reading)
    }

    @Test
    fun `everything wrong with a file is listed by line and code`() {
        val reading =
            csv(
                TWO_COLUMNS.copy(skipLines = 0, footerLines = 0),
                HEADER +
                    "R1,31/02/2026 10:00:00,a,Completed,5,,,\n" +
                    "R2,01/12/2026 10:00:00,a,Completed,5,6,,\n" +
                    "R3,01/12/2026 10:00:00,a,Completed,5.001,,,\n" +
                    "R4,01/12/2026 10:00:00,a\n" +
                    "R5,01/12/2025 10:00:00,a,Completed,5,,,\n" +
                    "${"R".repeat(101)},01/12/2026 10:00:00,a,Completed,5,,,\n" +
                    "R7,01/12/2026 10:00:00,a,Completed,five,,,\n",
            )

        assertEquals(
            listOf(
                StatementFinding(2, StatementFindingCode.DATE_INVALID),
                StatementFinding(3, StatementFindingCode.AMOUNT_INVALID),
                StatementFinding(4, StatementFindingCode.AMOUNT_INVALID),
                StatementFinding(5, StatementFindingCode.LINE_TOO_SHORT),
                StatementFinding(6, StatementFindingCode.OUTSIDE_PERIOD),
                StatementFinding(7, StatementFindingCode.REFERENCE_TOO_LONG),
                StatementFinding(8, StatementFindingCode.AMOUNT_INVALID),
            ),
            reading.findings,
        )
        assertEquals(emptyList(), reading.entries)
    }

    @Test
    fun `a file that is not what its profile says is refused as a whole`() {
        val layout = TWO_COLUMNS.copy(skipLines = 0, footerLines = 0)

        assertRefused(StatementFindingCode.COLUMN_MISSING, csv(layout, "Receipt,Completed\n"))
        assertRefused(StatementFindingCode.COLUMN_MISSING, csv(layout, ""))
        assertRefused(StatementFindingCode.FILE_UNREADABLE, csv(layout, HEADER + "\"never closed"))
        assertRefused(
            StatementFindingCode.FILE_UNREADABLE,
            csv(layout, "caf\u00E9", Charsets.ISO_8859_1),
        )
        assertRefused(StatementFindingCode.FILE_UNREADABLE, read(FileFormat.CAMT_053, "a,b"))
        assertRefused(StatementFindingCode.FILE_UNREADABLE, read(FileFormat.CAMT_053, "<a/>"))
        assertRefused(StatementFindingCode.FILE_UNREADABLE, read(FileFormat.MT940, "a,b"))
        assertRefused(
            StatementFindingCode.TOO_MANY_LINES,
            csv(layout, HEADER + "R1,01/12/2026 10:00:00,a,Completed,5,,,\n".repeat(150_001)),
        )
    }

    @Test
    fun `a day without a transaction is a statement too`() {
        val reading = csv(TWO_COLUMNS.copy(skipLines = 0, footerLines = 0), HEADER)

        assertEquals(StatementReading(emptyList(), null, emptyList()), reading)
    }

    @Test
    fun `an ISO statement is read by entry`() {
        val reading = read(FileFormat.CAMT_053, CAMT)

        assertEquals(emptyList(), reading.findings)
        assertEquals(
            listOf(
                key("2026-12-01", StatementDirection.IN, "2500.00", "BANKREF1"),
                key("2026-12-02", StatementDirection.OUT, "40.50", "E2E-9"),
            ),
            reading.entries.map { it.key },
        )
        val (received, paid) = reading.entries
        assertEquals("Shares December Transfer", received.text.details)
        assertEquals("Jane Doe", received.text.counterparty)
        assertEquals("Water Company", paid.text.counterparty)
        assertEquals(LocalDate.parse("2026-12-03"), paid.valueDate)
        assertEquals(listOf(1, 3), reading.entries.map { it.line })
        assertEquals(BigDecimal("-100.25"), reading.closingBalance)
    }

    @Test
    fun `an ISO statement with a document type or another currency is refused`() {
        val external =
            CAMT.replace(
                "<Document",
                "<!DOCTYPE d [<!ENTITY x SYSTEM \"file:///etc/hostname\">]><Document",
            )

        assertRefused(StatementFindingCode.FILE_UNREADABLE, read(FileFormat.CAMT_053, external))
        assertRefused(
            StatementFindingCode.CURRENCY_OTHER,
            read(FileFormat.CAMT_053, CAMT.replace("\"KES\">2500", "\"USD\">2500")),
        )
    }

    @Test
    fun `an ISO statement with a closing balance or a day that cannot be is refused`() {
        assertRefused(
            StatementFindingCode.AMOUNT_INVALID,
            read(FileFormat.CAMT_053, CAMT.replace("100.25", "100.001")),
        )
        assertRefused(
            StatementFindingCode.DATE_INVALID,
            read(FileFormat.CAMT_053, CAMT.replace("<Dt>2026-12-03", "<Dt>2026-02-30")),
        )
    }

    @Test
    fun `a file about two accounts is refused, and one in parts is not`() {
        val statement = CAMT.substringAfter("<BkToCstmrStmt>").substringBefore("</BkToCstmr")

        fun twice(
            first: String,
            second: String,
        ) = CAMT.replace(
            statement,
            listOf(first, second).joinToString("") {
                statement.replaceFirst("<Stmt>", "<Stmt><Acct><Id>$it</Id></Acct>")
            },
        )
        val iban = "<IBAN>KE12 3456</IBAN>"
        assertRefused(
            StatementFindingCode.ACCOUNTS_MIXED,
            read(FileFormat.CAMT_053, twice(iban, "<Othr><Id>99</Id></Othr>")),
        )
        val parts = read(FileFormat.CAMT_053, twice(iban, "<IBAN>ke123456</IBAN>"))
        assertEquals(emptyList(), parts.findings)
        assertRefused(
            StatementFindingCode.ACCOUNTS_MIXED,
            read(FileFormat.MT940, MT940 + "\n" + MT940.replace(":25:0", ":25:1")),
        )
    }

    @Test
    fun `a SWIFT statement is read by its fields`() {
        val reading = read(FileFormat.MT940, MT940)

        assertEquals(emptyList(), reading.findings)
        assertEquals(
            listOf(
                key("2026-12-01", StatementDirection.IN, "1500.50", "BANK77"),
                key("2026-12-02", StatementDirection.OUT, "20.00", "CUST5"),
                key("2026-12-02", StatementDirection.OUT, "7.00", null),
            ),
            reading.entries.map { it.key },
        )
        assertEquals(
            "JANE DOE SHARES",
            reading.entries
                .first()
                .text.details,
        )
        assertEquals("CHARGE", reading.entries[1].text.details)
        assertEquals(BigDecimal("2473.50"), reading.closingBalance)
        assertRefused(
            StatementFindingCode.CURRENCY_OTHER,
            read(FileFormat.MT940, MT940.replace("KES", "TZS")),
        )
    }

    @Test
    fun `a SWIFT booking of January may have value in December`() {
        val statement =
            MT940.replace(":61:2612011201C", ":61:2612310102C")
        val reading =
            StatementReader.read(
                statement.toByteArray(),
                FileFormat.MT940,
                null,
                "KES",
                StatementPeriod(LocalDate.parse("2026-12-01"), LocalDate.parse("2027-01-31")),
            )

        assertEquals(
            LocalDate.parse("2027-01-02"),
            reading.entries
                .first()
                .key.bookedOn,
        )
        assertEquals(LocalDate.parse("2026-12-31"), reading.entries.first().valueDate)
    }

    @Test
    fun `the text of a line is never printed`() {
        val entry = read(FileFormat.MT940, MT940).entries.first()

        assertFalse("JANE" in entry.toString())
    }

    private fun assertRefused(
        code: StatementFindingCode,
        reading: StatementReading,
    ) {
        assertEquals(listOf(code), reading.findings.map { it.code })
        assertEquals(emptyList(), reading.entries)
    }

    private fun csv(
        layout: FileLayout,
        text: String,
        charset: Charset = Charsets.UTF_8,
    ) = StatementReader.read(text.toByteArray(charset), FileFormat.CSV, layout, "KES", DECEMBER)

    private fun read(
        format: FileFormat,
        text: String,
    ) = StatementReader.read(text.toByteArray(), format, null, "KES", DECEMBER)

    private fun key(
        bookedOn: String,
        direction: StatementDirection,
        amount: String,
        reference: String?,
    ) = StatementLineKey(LocalDate.parse(bookedOn), direction, BigDecimal(amount), reference)

    private fun placed(vararg meanings: ColumnMeaning) =
        meanings.mapIndexed { index, meaning -> FileColumn(meaning, position = index + 1) }

    private companion object {
        const val HEADER = "Receipt,Completed,Details,Status,In,Out,Balance,Account\n"
        val DECEMBER = StatementPeriod(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-31"))
        val TWO_COLUMNS =
            FileLayout(
                columns =
                    listOf(
                        FileColumn(ColumnMeaning.REFERENCE, "Receipt"),
                        FileColumn(ColumnMeaning.BOOKED_DATE, "Completed"),
                        FileColumn(ColumnMeaning.DETAILS, "Details"),
                        FileColumn(ColumnMeaning.STATUS, "Status"),
                        FileColumn(ColumnMeaning.MONEY_IN, "In"),
                        FileColumn(ColumnMeaning.MONEY_OUT, "Out"),
                        FileColumn(ColumnMeaning.BALANCE, "Balance"),
                        FileColumn(ColumnMeaning.MEMBER_NUMBER, "Account"),
                    ),
                skipLines = 2,
                footerLines = 1,
                dateFormat = "dd/MM/yyyy HH:mm:ss",
                groupSeparator = ",",
                direction = AmountDirection.TWO_COLUMNS,
                acceptedStatuses = listOf("Completed"),
            )
        val CAMT =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.08"><BkToCstmrStmt><Stmt>
            <Bal><Tp><CdOrPrtry><Cd>OPBD</Cd></CdOrPrtry></Tp><Amt Ccy="KES">1.00</Amt>
              <CdtDbtInd>CRDT</CdtDbtInd></Bal>
            <Bal><Tp><CdOrPrtry><Cd>CLBD</Cd></CdOrPrtry></Tp><Amt Ccy="KES">100.25</Amt>
              <CdtDbtInd>DBIT</CdtDbtInd></Bal>
            <Ntry><Amt Ccy="KES">2500</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts><Cd>BOOK</Cd></Sts>
              <BookgDt><Dt>2026-12-01</Dt></BookgDt><AcctSvcrRef>BankRef1</AcctSvcrRef>
              <NtryDtls><TxDtls><Refs><EndToEndId>X</EndToEndId></Refs>
                <RltdPties><Dbtr><Pty><Nm>Jane Doe</Nm></Pty></Dbtr></RltdPties>
                <RmtInf><Ustrd>Shares</Ustrd><Ustrd>December</Ustrd></RmtInf></TxDtls></NtryDtls>
              <AddtlNtryInf>Transfer</AddtlNtryInf></Ntry>
            <Ntry><Amt Ccy="KES">9</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts>PDNG</Sts></Ntry>
            <Ntry><Amt Ccy="KES">40.50</Amt><CdtDbtInd>DBIT</CdtDbtInd><Sts>BOOK</Sts>
              <BookgDt><DtTm>2026-12-02T09:00:00+03:00</DtTm></BookgDt>
              <ValDt><Dt>2026-12-03</Dt></ValDt>
              <NtryDtls><TxDtls><Refs><EndToEndId>e2e-9</EndToEndId></Refs>
                <RltdPties><Cdtr><Nm>Water Company</Nm></Cdtr></RltdPties></TxDtls></NtryDtls></Ntry>
            </Stmt></BkToCstmrStmt></Document>
            """.trimIndent()
        val MT940 =
            """
            {1:F01BANKKENAXXXX0000000000}{2:I940CLIENTXXXXN}{4:
            :20:STMT1
            :25:0123456789
            :28C:1/1
            :60F:C261130KES1000,00
            :61:2612011201C1500,5NTRFCUST4//BANK77
            :86:JANE DOE
            SHARES
            :61:261202D20,NCHGCUST5
            CHARGE
            :61:2612021202RC7,00NTRFNONREF
            :62F:C261202KES2473,50
            -}
            """.trimIndent()
    }
}
