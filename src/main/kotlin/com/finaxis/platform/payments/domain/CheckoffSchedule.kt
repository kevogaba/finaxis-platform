package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** What an employer is asked to deduct from one person. Its text form shows no person. */
data class CheckoffFileLine(
    val payrollNumber: String,
    val name: String,
    val amount: BigDecimal,
) {
    override fun toString(): String = "CheckoffFileLine()"
}

/** What every line of a schedule file may repeat. */
data class CheckoffFileHeading(
    val employerCode: String,
    val period: LocalDate,
    val currencyCode: String,
)

/**
 * Writes a deduction schedule as the employer reads it (#575, ADR 0067 M9, M15): one line for each
 * person, by payroll number.
 */
object CheckoffFileWriter {
    private val PERIOD = DateTimeFormatter.ofPattern("yyyy-MM")
    private const val FORMULA_STARTS = "=+-@\t\r"

    /** The file, or null when its character set cannot hold a text in it. */
    fun write(
        layout: FileLayout,
        heading: CheckoffFileHeading,
        lines: List<CheckoffFileLine>,
    ): ByteArray? =
        DelimitedFileWriter.write(
            layout,
            lines
                .sortedWith(compareBy({ it.payrollNumber }, { it.name }))
                .map { line -> layout.columns.map { cell(it, layout, heading, line) } },
        )

    private fun cell(
        column: FileColumn,
        layout: FileLayout,
        heading: CheckoffFileHeading,
        line: CheckoffFileLine,
    ): String =
        when (column.meaning) {
            ColumnMeaning.PAYROLL_NUMBER -> {
                line.payrollNumber
            }

            ColumnMeaning.AMOUNT -> {
                DelimitedFileWriter.amount(line.amount, layout, heading.currencyCode)
            }

            ColumnMeaning.MEMBER_NAME -> {
                harmless(line.name)
            }

            ColumnMeaning.EMPLOYER_CODE -> {
                harmless(heading.employerCode)
            }

            ColumnMeaning.PERIOD -> {
                heading.period.format(PERIOD)
            }

            ColumnMeaning.FIXED_TEXT -> {
                column.text.orEmpty()
            }

            else -> {
                error("A deduction schedule has no column ${column.meaning.name}.")
            }
        }

    /**
     * A payroll clerk opens the file in a spreadsheet, which would run a text such as `=1+1`. A
     * payroll number is left as it is, because the employer finds the person by it.
     */
    private fun harmless(text: String): String =
        if (text.firstOrNull()?.let { it in FORMULA_STARTS } == true) "'$text" else text
}

/** The digest of a schedule: the same members, obligations and amounts give the same one. */
object CheckoffDigest {
    /** SHA-256 over [lines], whatever their order. */
    fun of(lines: List<CheckoffLine>): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        lines.map(::text).sorted().forEach { digest.update("$it\n".toByteArray()) }
        return digest.digest()
    }

    private fun text(line: CheckoffLine): String {
        val expected = line.expectation
        return listOf(
            line.memberId.toString(),
            line.exclusion?.name.orEmpty(),
            expected?.type?.name.orEmpty(),
            expected?.amount?.let(::plain).orEmpty(),
            expected?.overdue?.let(::plain).orEmpty(),
            expected?.reference.orEmpty(),
        ).joinToString("|")
    }

    private fun plain(amount: BigDecimal): String = amount.stripTrailingZeros().toPlainString()
}
