package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** One row of an opening-shares file, read but not yet judged. The string form holds no cell. */
data class ShareOpeningRow(
    val row: Int,
    val memberNumber: String,
    val productCode: String,
    val amount: BigDecimal,
    val firstPaidOn: LocalDate?,
) {
    override fun toString(): String = "ShareOpeningRow(row=$row)"
}

/** The rule a row broke. It never carries the cell. */
data class ShareRowProblem(
    val row: Int,
    val code: String,
)

/** What a file holds: its rows, and every problem found in reading them. */
data class ShareOpeningCsvContent(
    val rows: List<ShareOpeningRow>,
    val problems: List<ShareRowProblem>,
)

/**
 * Reads the file of what members had paid for shares (#563, ADR 0064 S7), in the form of the
 * opening balances' own import: a JSON string field, so no quoting is understood and a `"` is
 * refused. The first line is exactly [HEADER]. A leading byte-order mark, `\r\n` line endings and
 * rows whose cells are all empty, which spreadsheets leave at the end, are accepted. Row numbers
 * count the header as row 1. A row's first problem is the one reported.
 */
object ShareOpeningCsv {
    /** The header a file must open with, exactly. */
    const val HEADER = "member_number,product_code,amount,first_paid_on"

    /** The most rows one file holds; a larger society loads several. */
    const val MAX_ROWS = 2_000

    const val HEADER_INVALID = "header_invalid"
    const val NO_ROWS = "no_rows"
    const val TOO_MANY_ROWS = "too_many_rows"
    const val QUOTE_NOT_SUPPORTED = "quote_not_supported"
    const val COLUMN_COUNT = "column_count"
    const val VALUE_MISSING = "value_missing"
    const val AMOUNT_INVALID = "amount_invalid"
    const val DATE_INVALID = "date_invalid"

    private const val COLUMNS = 4
    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val AMOUNT = Regex("^[0-9]{1,17}(\\.[0-9]{1,6})?$")
    private val DATE =
        DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT)

    /** Reads [csv]; a problem of the file itself leaves no rows. */
    fun read(csv: String): ShareOpeningCsvContent {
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

    private fun read(stated: List<Pair<Int, String>>): ShareOpeningCsvContent {
        val rows = ArrayList<ShareOpeningRow>(stated.size)
        val problems = ArrayList<ShareRowProblem>()
        stated.forEach { (row, line) ->
            val cells = line.split(",").map { it.trim() }
            val problem = problemOf(line, cells)
            if (problem == null) {
                rows += rowOf(row, cells)
            } else {
                problems += ShareRowProblem(row, problem)
            }
        }
        return ShareOpeningCsvContent(rows, problems)
    }

    private fun refused(code: String) =
        ShareOpeningCsvContent(emptyList(), listOf(ShareRowProblem(1, code)))

    private fun problemOf(
        line: String,
        cells: List<String>,
    ): String? =
        when {
            '"' in line -> QUOTE_NOT_SUPPORTED
            cells.size != COLUMNS -> COLUMN_COUNT
            cells[0].isEmpty() || cells[1].isEmpty() -> VALUE_MISSING
            !AMOUNT.matches(cells[2]) -> AMOUNT_INVALID
            cells.last().isNotEmpty() && date(cells.last()) == null -> DATE_INVALID
            else -> null
        }

    private fun rowOf(
        row: Int,
        cells: List<String>,
    ) = ShareOpeningRow(row, cells[0], cells[1], BigDecimal(cells[2]), date(cells.last()))

    private fun date(cell: String): LocalDate? =
        try {
            LocalDate.parse(cell, DATE)
        } catch (ignored: DateTimeParseException) {
            null
        }
}
