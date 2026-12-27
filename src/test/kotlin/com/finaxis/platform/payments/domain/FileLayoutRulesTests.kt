package com.finaxis.platform.payments.domain

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What a file profile's layout must state before anything reads or writes with it (#568, M9). */
class FileLayoutRulesTests {
    private val statement =
        FileLayout(
            columns =
                listOf(
                    FileColumn(ColumnMeaning.BOOKED_DATE, header = "Completion Time"),
                    FileColumn(ColumnMeaning.REFERENCE, header = "Receipt No."),
                    FileColumn(ColumnMeaning.MONEY_IN, header = "Paid In"),
                    FileColumn(ColumnMeaning.MONEY_OUT, header = "Withdrawn"),
                ),
            dateFormat = "yyyy-MM-dd HH:mm:ss",
            groupSeparator = ",",
            direction = AmountDirection.TWO_COLUMNS,
        )
    private val payout =
        FileLayout(
            columns =
                listOf(
                    FileColumn(ColumnMeaning.ACCOUNT, header = "MSISDN"),
                    FileColumn(ColumnMeaning.AMOUNT, header = "Amount"),
                    FileColumn(ColumnMeaning.FIXED_TEXT, header = "Type", text = "NATIONAL_ID"),
                    FileColumn(ColumnMeaning.FIXED_TEXT, header = "Comment", text = "SACCO"),
                    FileColumn(ColumnMeaning.REFERENCE, header = "Reference"),
                ),
        )

    @Test
    fun `a complete layout of each kind is accepted`() {
        accepted(FileKind.STATEMENT, statement)
        accepted(FileKind.PAYOUT_BATCH, payout)
        accepted(FileKind.CHECKOFF_REMITTANCE, remittance())
        accepted(
            FileKind.CHECKOFF_SCHEDULE,
            remittance().copy(
                columns = remittance().columns + FileColumn(ColumnMeaning.PERIOD, "Month"),
            ),
        )
    }

    @Test
    fun `each required meaning is named when it is missing`() {
        refused(FileKind.STATEMENT, statement.without(ColumnMeaning.REFERENCE), "REFERENCE")
        refused(FileKind.PAYOUT_BATCH, payout.without(ColumnMeaning.ACCOUNT), "ACCOUNT")
        refused(
            FileKind.CHECKOFF_REMITTANCE,
            remittance().without(ColumnMeaning.PAYROLL_NUMBER),
            "PAYROLL_NUMBER",
        )
    }

    @Test
    fun `a meaning of another kind of file is refused`() {
        refused(
            FileKind.STATEMENT,
            statement.copy(columns = statement.columns + column(ColumnMeaning.PAYROLL_NUMBER)),
            "PAYROLL_NUMBER",
        )
    }

    @Test
    fun `a file that is read finds every column by header, or by position without one`() {
        refused(FileKind.STATEMENT, statement.copy(hasHeader = false), "position")
        val placed =
            statement.copy(
                hasHeader = false,
                columns =
                    statement.columns.mapIndexed { index, column ->
                        column.copy(header = null, position = index + 1)
                    },
            )
        accepted(FileKind.STATEMENT, placed)
        refused(FileKind.STATEMENT, placed.copy(hasHeader = true), "header")
        refused(
            FileKind.STATEMENT,
            placed.copy(columns = placed.columns.map { it.copy(position = 1) }),
            "twice",
        )
        refused(
            FileKind.STATEMENT,
            statement.copy(columns = statement.columns.map { it.copy(header = "Same") }),
            "twice",
        )
    }

    @Test
    fun `a meaning is stated once, except fixed text`() {
        refused(
            FileKind.PAYOUT_BATCH,
            payout.copy(columns = payout.columns + FileColumn(ColumnMeaning.AMOUNT, "Again")),
            "twice",
        )
        refused(
            FileKind.PAYOUT_BATCH,
            payout.copy(columns = payout.columns + FileColumn(ColumnMeaning.FIXED_TEXT, "Blank")),
            "text",
        )
    }

    @Test
    fun `a statement says how it tells money in from money out`() {
        refused(FileKind.STATEMENT, statement.copy(direction = null), "direction")
        refused(FileKind.STATEMENT, statement.without(ColumnMeaning.MONEY_OUT), "MONEY_OUT")
        val coded =
            statement.copy(
                direction = AmountDirection.CODE,
                columns =
                    statement.columns.filterNot {
                        it.meaning in setOf(ColumnMeaning.MONEY_IN, ColumnMeaning.MONEY_OUT)
                    } + column(ColumnMeaning.AMOUNT) + column(ColumnMeaning.DIRECTION),
                inCodes = listOf("CR"),
                outCodes = listOf("DR"),
            )
        accepted(FileKind.STATEMENT, coded)
        refused(FileKind.STATEMENT, coded.copy(outCodes = emptyList()), "codes")
        refused(FileKind.STATEMENT, coded.copy(outCodes = listOf("CR")), "codes")
        val signed =
            coded
                .without(ColumnMeaning.DIRECTION)
                .copy(
                    direction = AmountDirection.SIGNED,
                    inCodes = emptyList(),
                    outCodes = emptyList(),
                )
        accepted(FileKind.STATEMENT, signed)
        refused(FileKind.STATEMENT, signed.copy(inCodes = listOf("CR")), "codes")
        refused(
            FileKind.PAYOUT_BATCH,
            payout.copy(direction = AmountDirection.SIGNED),
            "direction",
        )
    }

    @Test
    fun `a status column and the statuses it accepts come together`() {
        val completed = listOf("Completed")
        refused(FileKind.STATEMENT, statement.copy(acceptedStatuses = completed), "status")
        val withStatus = statement.copy(columns = statement.columns + column(ColumnMeaning.STATUS))
        refused(FileKind.STATEMENT, withStatus, "status")
        accepted(FileKind.STATEMENT, withStatus.copy(acceptedStatuses = completed))
    }

    @Test
    fun `a date pattern must be able to read a whole date`() {
        listOf(null, "dd/MM", "not a pattern", "HH:mm").forEach {
            refused(FileKind.STATEMENT, statement.copy(dateFormat = it), "date")
        }
        listOf("dd/MM/yyyy", "dd-MMM-yy", "yyyyMMdd").forEach {
            accepted(FileKind.STATEMENT, statement.copy(dateFormat = it))
        }
        refused(FileKind.PAYOUT_BATCH, payout.copy(dateFormat = "dd/MM/yyyy"), "date")
    }

    @Test
    fun `the separators are distinct and the skipped lines few`() {
        refused(FileKind.STATEMENT, statement.copy(decimalSeparator = ","), "separator")
        refused(FileKind.STATEMENT, statement.copy(groupSeparator = "x"), "separator")
        refused(FileKind.STATEMENT, statement.copy(skipLines = 101), "lines")
        refused(FileKind.STATEMENT, statement.copy(footerLines = -1), "lines")
    }

    @Test
    fun `a published standard states no layout and is for statements only`() {
        listOf(FileFormat.CAMT_053, FileFormat.MT940).forEach { format ->
            assertNull(FileLayoutRules.problem(FileKind.STATEMENT, format, null))
            assertNotNull(FileLayoutRules.problem(FileKind.STATEMENT, format, statement))
            assertNotNull(FileLayoutRules.problem(FileKind.PAYOUT_BATCH, format, null))
        }
        assertNotNull(FileLayoutRules.problem(FileKind.STATEMENT, FileFormat.CSV, null))
    }

    @Test
    fun `a text holds no control character`() {
        val hidden = FileColumn(ColumnMeaning.FIXED_TEXT, header = "Other", text = "A\u0000B")
        refused(FileKind.PAYOUT_BATCH, payout.copy(columns = payout.columns + hidden), "text")
    }

    @Test
    fun `the texts together fit what a layout may hold`() {
        refused(FileKind.PAYOUT_BATCH, payout.filledWith("\u00e9".repeat(98)), "bytes")
        accepted(FileKind.PAYOUT_BATCH, payout.filledWith("x".repeat(38)))
    }

    /** As many columns as a layout may have, each with a header and a text of [text]. */
    private fun FileLayout.filledWith(text: String) =
        copy(
            columns =
                columns +
                    List(FileLayoutRules.MAX_COLUMNS - columns.size) {
                        FileColumn(ColumnMeaning.FIXED_TEXT, header = "$it$text", text = text)
                    },
        )

    private fun remittance() =
        FileLayout(
            columns = listOf(column(ColumnMeaning.PAYROLL_NUMBER), column(ColumnMeaning.AMOUNT)),
        )

    private fun column(meaning: ColumnMeaning) = FileColumn(meaning, header = meaning.name)

    private fun FileLayout.without(meaning: ColumnMeaning) =
        copy(columns = columns.filterNot { it.meaning == meaning })

    private fun accepted(
        kind: FileKind,
        layout: FileLayout,
    ) = assertNull(FileLayoutRules.problem(kind, FileFormat.CSV, layout))

    private fun refused(
        kind: FileKind,
        layout: FileLayout,
        naming: String,
    ) = assertContains(
        assertNotNull(FileLayoutRules.problem(kind, FileFormat.CSV, layout)),
        naming,
        ignoreCase = true,
    )
}
