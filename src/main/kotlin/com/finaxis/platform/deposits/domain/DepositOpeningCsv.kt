package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** A column of a file of opening balances; its header is the name in lower case. */
enum class OpeningColumn(
    /** Whether every row states it. */
    val required: Boolean,
    private val form: CellForm,
) {
    MEMBER_NUMBER(true, CellForm.TEXT),
    PRODUCT_CODE(true, CellForm.TEXT),
    OLD_ACCOUNT_NUMBER(true, CellForm.OLD_NUMBER),
    AMOUNT(true, CellForm.AMOUNT),
    MONTHLY_AMOUNT(false, CellForm.AMOUNT),
    LAST_ACTIVITY_ON(false, CellForm.DATE),
    ACCRUED_INTEREST(false, CellForm.AMOUNT),
    RATE_PERCENT(false, CellForm.RATE),
    PLACED_ON(false, CellForm.DATE),
    MATURES_ON(false, CellForm.DATE),
    INSTRUCTION(false, CellForm.INSTRUCTION),
    ;

    /** What is wrong with [cell] here, or null. */
    internal fun problemOf(cell: String): String? =
        if (cell.isEmpty()) {
            DepositOpeningCsv.VALUE_MISSING.takeIf { required }
        } else {
            form.problem.takeUnless { form.reads(cell) }
        }
}

/** What a cell may hold, and the code of one that holds something else. */
internal enum class CellForm(
    val problem: String,
    val reads: (String) -> Boolean,
) {
    TEXT(DepositOpeningCsv.VALUE_MISSING, String::isNotEmpty),
    OLD_NUMBER("old_number_invalid", Regex("^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$")::matches),
    AMOUNT("amount_invalid", Regex("^[0-9]{1,17}(\\.[0-9]{1,6})?$")::matches),
    RATE("rate_invalid", Regex("^[0-9]{1,3}(\\.[0-9]{1,6})?$")::matches),
    DATE("date_invalid", { DepositOpeningCsv.date(it) != null }),
    INSTRUCTION(
        "instruction_invalid",
        { cell -> TermInstruction.entries.any { it.name == cell } },
    ),
}

/** One row of the file, read but not yet judged. The string form holds no cell. */
class DepositOpeningRow(
    val row: Int,
    private val cells: Map<OpeningColumn, String>,
) {
    /** What the row states in [column], or null when it is empty or the file has none. */
    fun text(column: OpeningColumn): String? = cells[column]?.ifEmpty { null }

    /** The amount or rate in [column]. */
    fun number(column: OpeningColumn): BigDecimal? = text(column)?.let(::BigDecimal)

    /** The day in [column]. */
    fun date(column: OpeningColumn): LocalDate? = text(column)?.let(DepositOpeningCsv::date)

    override fun toString(): String = "DepositOpeningRow(row=$row)"
}

/** The rule a row broke. It never carries the cell. */
data class DepositRowProblem(
    val row: Int,
    val code: String,
)

/** What a file holds: its rows, and every problem found in reading them. */
data class DepositOpeningCsvContent(
    val rows: List<DepositOpeningRow>,
    val problems: List<DepositRowProblem>,
)

/**
 * Reads the file of what members' accounts held (#601, ADR 0068 N14), in the form of the opening
 * shares: no quoting is understood and a `"` is refused, and the first line is exactly the header
 * of the family's columns. A leading byte-order mark, `\r\n` line endings and rows whose cells are
 * all empty are accepted. Row numbers count the header as row 1. A row's first problem is the one
 * reported.
 */
object DepositOpeningCsv {
    /** The most rows one file holds; a larger society loads several. */
    const val MAX_ROWS = 2_000

    const val HEADER_INVALID = "header_invalid"
    const val NO_ROWS = "no_rows"
    const val TOO_MANY_ROWS = "too_many_rows"
    const val QUOTE_NOT_SUPPORTED = "quote_not_supported"
    const val COLUMN_COUNT = "column_count"
    const val VALUE_MISSING = "value_missing"

    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val DATE =
        DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT)

    /** The header a file of [columns] opens with. */
    fun header(columns: List<OpeningColumn>): String =
        columns.joinToString(",") { it.name.lowercase() }

    /** Reads [csv]; a problem of the file itself leaves no rows. */
    fun read(
        columns: List<OpeningColumn>,
        csv: String,
    ): DepositOpeningCsvContent {
        val lines = csv.removePrefix(BYTE_ORDER_MARK).lines()
        if (lines.first() != header(columns)) return refused(HEADER_INVALID)
        val stated =
            lines
                .mapIndexed { index, line -> index + 1 to line }
                .drop(1)
                .filter { (_, line) -> line.any { it != ',' && !it.isWhitespace() } }
        return when {
            stated.isEmpty() -> refused(NO_ROWS)
            stated.size > MAX_ROWS -> refused(TOO_MANY_ROWS)
            else -> read(columns, stated)
        }
    }

    internal fun date(cell: String): LocalDate? =
        try {
            LocalDate.parse(cell, DATE)
        } catch (ignored: DateTimeParseException) {
            null
        }

    private fun read(
        columns: List<OpeningColumn>,
        stated: List<Pair<Int, String>>,
    ): DepositOpeningCsvContent {
        val rows = ArrayList<DepositOpeningRow>(stated.size)
        val problems = ArrayList<DepositRowProblem>()
        stated.forEach { (row, line) ->
            val cells = line.split(",").map { it.trim() }
            val problem =
                when {
                    '"' in line -> {
                        QUOTE_NOT_SUPPORTED
                    }

                    cells.size != columns.size -> {
                        COLUMN_COUNT
                    }

                    else -> {
                        columns.zip(cells).firstNotNullOfOrNull { (at, cell) ->
                            at.problemOf(cell)
                        }
                    }
                }
            if (problem == null) {
                rows += DepositOpeningRow(row, columns.zip(cells).toMap())
            } else {
                problems += DepositRowProblem(row, problem)
            }
        }
        return DepositOpeningCsvContent(rows, problems)
    }

    private fun refused(code: String) =
        DepositOpeningCsvContent(emptyList(), listOf(DepositRowProblem(1, code)))
}
