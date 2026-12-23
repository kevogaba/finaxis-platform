package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.domain.PostingSide
import java.math.BigDecimal

/** One row of an opening-balance CSV file, parsed but not yet judged (#520, R2). */
data class OpeningCsvRow(
    val row: Int,
    val accountCode: String,
    val branchCode: String?,
    val currency: String,
    val side: PostingSide,
    val amount: BigDecimal,
    val exchangeRate: BigDecimal?,
    val subledgerItemCount: Int?,
)

/** A row the parser refuses, and the rule it broke. Never carries the cell's text. */
data class OpeningRowProblem(
    val row: Int,
    val code: String,
)

/** What [OpeningCsvParser.parse] made of a file: its rows, and every problem it found. */
data class OpeningCsvParse(
    val rows: List<OpeningCsvRow>,
    val problems: List<OpeningRowProblem>,
)

/**
 * Parses an opening batch's CSV (#520, ADR 0061 B4, R2). The file is a JSON string field, so no
 * quoting is understood: a `"` anywhere is refused rather than read.
 *
 * The first line is exactly [HEADER]. A leading byte-order mark, `\r\n` line endings and one
 * trailing newline are accepted. Cells are trimmed and split on `,`. An empty branch is head
 * office and an empty rate is one, which only a functional line may carry (the judgement is
 * [OpeningLinePolicy]'s). Row numbers count the header as row 1. A row's first problem is the one
 * reported, and any problem refuses the whole file.
 */
object OpeningCsvParser {
    /** The header a file must open with, exactly. */
    const val HEADER =
        "account_code,branch_code,currency,direction,amount,exchange_rate,subledger_item_count"

    /** Row problems, the codes a refusal names (never a cell). */
    const val HEADER_INVALID = "header_invalid"
    const val QUOTE_NOT_SUPPORTED = "quote_not_supported"
    const val COLUMN_COUNT = "column_count"
    const val DIRECTION_INVALID = "direction_invalid"
    const val NUMBER_INVALID = "number_invalid"

    private const val COLUMNS = 7
    private const val ACCOUNT = 0
    private const val BRANCH = 1
    private const val CURRENCY = 2
    private const val DIRECTION = 3
    private const val AMOUNT = 4
    private const val RATE = 5
    private const val ITEMS = 6
    private const val BYTE_ORDER_MARK = "\uFEFF"
    private val NUMBER = Regex("^[0-9]{1,17}(\\.[0-9]{1,10})?$")
    private val ITEM_COUNT = Regex("^[0-9]{1,9}$")

    /** Parses [csv]: every row, or every problem, and each row is one or the other. */
    fun parse(csv: String): OpeningCsvParse {
        val lines =
            csv
                .removePrefix(BYTE_ORDER_MARK)
                .removeSuffix("\n")
                .split("\n")
                .map { it.removeSuffix("\r") }
        if (lines.first() != HEADER) {
            return OpeningCsvParse(emptyList(), listOf(OpeningRowProblem(1, HEADER_INVALID)))
        }
        val parsed = lines.drop(1).mapIndexed { index, line -> parseRow(index + 2, line) }
        return OpeningCsvParse(
            rows = parsed.mapNotNull { it.first },
            problems = parsed.mapNotNull { it.second },
        )
    }

    /** Either the row, or its first problem. */
    private fun parseRow(
        row: Int,
        line: String,
    ): Pair<OpeningCsvRow?, OpeningRowProblem?> {
        val code = problemOf(line) ?: return rowOf(row, line.split(",").map { it.trim() }) to null
        return null to OpeningRowProblem(row, code)
    }

    /** The first rule [line] breaks, or null. */
    private fun problemOf(line: String): String? {
        val cells = line.split(",").map { it.trim() }
        return when {
            line.contains('"') -> {
                QUOTE_NOT_SUPPORTED
            }

            cells.size != COLUMNS -> {
                COLUMN_COUNT
            }

            cells[DIRECTION] != PostingSide.DEBIT.name &&
                cells[DIRECTION] != PostingSide.CREDIT.name -> {
                DIRECTION_INVALID
            }

            !numbersValid(cells) -> {
                NUMBER_INVALID
            }

            else -> {
                null
            }
        }
    }

    /** The amount, the optional rate and the optional item count are each well formed. */
    private fun numbersValid(cells: List<String>): Boolean {
        val items = cells[ITEMS]
        return NUMBER.matches(cells[AMOUNT]) &&
            (cells[RATE].isEmpty() || NUMBER.matches(cells[RATE])) &&
            (items.isEmpty() || (ITEM_COUNT.matches(items) && items.toInt() > 0))
    }

    private fun rowOf(
        row: Int,
        cells: List<String>,
    ): OpeningCsvRow =
        OpeningCsvRow(
            row = row,
            accountCode = cells[ACCOUNT],
            branchCode = cells[BRANCH].takeIf { it.isNotEmpty() },
            currency = cells[CURRENCY],
            side = PostingSide.valueOf(cells[DIRECTION]),
            amount = BigDecimal(cells[AMOUNT]),
            exchangeRate = cells[RATE].takeIf { it.isNotEmpty() }?.let(::BigDecimal),
            subledgerItemCount = cells[ITEMS].takeIf { it.isNotEmpty() }?.toInt(),
        )
}

/**
 * The refusal detail both import routes share (#520): `Row 4: account_unknown. Row 9:
 * number_invalid.`, at most [LIMIT] rows, then `and n more.` Row numbers only, never a cell.
 */
object OpeningProblemDetail {
    /** How many problem rows a refusal names before it counts the rest. */
    const val LIMIT = 20

    /** The detail for [problems] given as `(row, code)` pairs, in the order given. */
    fun of(problems: List<Pair<Int, String>>): String {
        val named = problems.take(LIMIT).joinToString(" ") { (row, code) -> "Row $row: $code." }
        val rest = problems.size - LIMIT
        return if (rest > 0) "$named and $rest more." else named
    }
}
