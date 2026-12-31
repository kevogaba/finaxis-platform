package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** A column of a file of old loans, in their order; its header is the name in lower case. */
enum class LoanOpeningColumn(
    /** Whether every row states it. An amount or a count that is left out is zero. */
    val required: Boolean,
    private val form: LoanCellForm,
) {
    MEMBER_NUMBER(true, LoanCellForm.TEXT),
    PRODUCT_CODE(true, LoanCellForm.TEXT),
    OLD_LOAN_NUMBER(true, LoanCellForm.OLD_NUMBER),
    PAID_OUT_ON(true, LoanCellForm.DATE),
    ORIGINAL_PRINCIPAL(true, LoanCellForm.AMOUNT),
    PRINCIPAL(true, LoanCellForm.AMOUNT),
    ACCRUED_INTEREST(false, LoanCellForm.AMOUNT),
    FEES(false, LoanCellForm.AMOUNT),
    PENALTIES(false, LoanCellForm.AMOUNT),
    PRINCIPAL_OVERDUE(false, LoanCellForm.AMOUNT),
    INTEREST_OVERDUE(false, LoanCellForm.AMOUNT),
    OVERDUE_SINCE(false, LoanCellForm.DATE),
    ANNUAL_RATE(true, LoanCellForm.RATE),
    INSTALMENTS_LEFT(true, LoanCellForm.COUNT),
    NEXT_DUE_ON(false, LoanCellForm.DATE),
    TIMES_RESTRUCTURED(false, LoanCellForm.COUNT),
    PLEDGED_AMOUNT(false, LoanCellForm.AMOUNT),
    ;

    /** What is wrong with [cell] here, or null. */
    internal fun problemOf(cell: String): String? =
        if (cell.isEmpty()) {
            LoanOpeningCsv.VALUE_MISSING.takeIf { required }
        } else {
            form.problem.takeUnless { form.reads(cell) }
        }
}

/** What a cell may hold, and the code of one that holds something else. */
internal enum class LoanCellForm(
    val problem: String,
    val reads: (String) -> Boolean,
) {
    TEXT(LoanOpeningCsv.VALUE_MISSING, String::isNotEmpty),
    OLD_NUMBER("old_number_invalid", Regex("^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$")::matches),
    AMOUNT("amount_invalid", Regex("^[0-9]{1,17}(\\.[0-9]{1,6})?$")::matches),
    RATE("rate_invalid", Regex("^[0-9]{1,3}(\\.[0-9]{1,6})?$")::matches),
    COUNT("count_invalid", Regex("^[0-9]{1,3}$")::matches),
    DATE("date_invalid", { LoanOpeningCsv.date(it) != null }),
}

/** One row of the file, read but not yet judged. The string form holds no cell. */
class LoanOpeningRow(
    val row: Int,
    private val cells: Map<LoanOpeningColumn, String>,
) {
    /** What the row states in [column], or null when it is empty. */
    fun text(column: LoanOpeningColumn): String? = cells[column]?.ifEmpty { null }

    /** The amount or rate in [column]; zero when it is empty. */
    fun number(column: LoanOpeningColumn): BigDecimal =
        text(column)?.let(::BigDecimal) ?: BigDecimal.ZERO

    /** The count in [column]; zero when it is empty. */
    fun count(column: LoanOpeningColumn): Int = text(column)?.toInt() ?: 0

    /** The day in [column]. */
    fun date(column: LoanOpeningColumn): LocalDate? = text(column)?.let(LoanOpeningCsv::date)

    override fun toString(): String = "LoanOpeningRow(row=$row)"
}

/** The rule a row broke. It never carries the cell. */
data class LoanRowProblem(
    val row: Int,
    val code: String,
)

/** What a file holds: its rows, and every problem found in reading them. */
data class LoanOpeningCsvContent(
    val rows: List<LoanOpeningRow>,
    val problems: List<LoanRowProblem>,
)

/**
 * Reads the file of the loans that ran in the old books (#618, ADR 0069 N17), in the form of the
 * files of opening shares and deposits: no quoting is understood and a `"` is refused, and the
 * first line is exactly [HEADER]. A leading byte-order mark, `\r\n` line endings and rows whose
 * cells are all empty are accepted. Row numbers count the header as row 1. A row's first problem
 * is the one reported.
 */
object LoanOpeningCsv {
    /** The most rows one file holds; a larger society loads several. */
    const val MAX_ROWS = 2_000

    const val HEADER_INVALID = "header_invalid"
    const val NO_ROWS = "no_rows"
    const val TOO_MANY_ROWS = "too_many_rows"
    const val QUOTE_NOT_SUPPORTED = "quote_not_supported"
    const val COLUMN_COUNT = "column_count"
    const val VALUE_MISSING = "value_missing"

    /** What a file opens with. */
    val HEADER: String = LoanOpeningColumn.entries.joinToString(",") { it.name.lowercase() }

    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val DATE =
        DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT)

    /** Reads [csv]; a problem of the file itself leaves no rows. */
    fun read(csv: String): LoanOpeningCsvContent {
        val lines = csv.removePrefix(BYTE_ORDER_MARK).lines()
        if (lines.first() != HEADER) return refused(HEADER_INVALID)
        val stated =
            lines
                .mapIndexed { index, line -> index + 1 to line }
                .drop(1)
                .filter { (_, line) -> line.any { it != ',' && !it.isWhitespace() } }
        return when {
            stated.isEmpty() -> refused(NO_ROWS)
            stated.size > MAX_ROWS -> refused(TOO_MANY_ROWS)
            else -> read(stated)
        }
    }

    internal fun date(cell: String): LocalDate? =
        try {
            LocalDate.parse(cell, DATE)
        } catch (_: DateTimeParseException) {
            null
        }

    private fun read(stated: List<Pair<Int, String>>): LoanOpeningCsvContent {
        val rows = ArrayList<LoanOpeningRow>(stated.size)
        val problems = ArrayList<LoanRowProblem>()
        stated.forEach { (row, line) ->
            val cells = line.split(",").map { it.trim() }
            val problem = problemOf(line, cells)
            if (problem == null) {
                rows += LoanOpeningRow(row, LoanOpeningColumn.entries.zip(cells).toMap())
            } else {
                problems += LoanRowProblem(row, problem)
            }
        }
        return LoanOpeningCsvContent(rows, problems)
    }

    private fun problemOf(
        line: String,
        cells: List<String>,
    ): String? {
        val columns = LoanOpeningColumn.entries
        return when {
            '"' in line -> {
                QUOTE_NOT_SUPPORTED
            }

            cells.size != columns.size -> {
                COLUMN_COUNT
            }

            else -> {
                columns.zip(cells).firstNotNullOfOrNull { (at, cell) -> at.problemOf(cell) }
            }
        }
    }

    private fun refused(code: String) =
        LoanOpeningCsvContent(emptyList(), listOf(LoanRowProblem(1, code)))
}
