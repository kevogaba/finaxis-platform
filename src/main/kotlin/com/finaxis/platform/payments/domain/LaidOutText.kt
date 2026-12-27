package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.nio.charset.Charset

/** One record of a file, by what its columns mean. */
internal class LaidOutRow(
    private val record: DelimitedRecord,
    private val places: Map<ColumnMeaning, Int>,
) {
    val line = record.line

    init {
        if (places.values.any { it >= record.cells.size }) {
            StatementLines.refuse(line, StatementFindingCode.LINE_TOO_SHORT)
        }
    }

    /** Whether the layout has a column for [meaning]. */
    fun has(meaning: ColumnMeaning): Boolean = meaning in places

    /** The trimmed cell, null when it is blank or the layout has no such column. */
    operator fun get(meaning: ColumnMeaning): String? =
        places[meaning]?.let { record.cells[it].trim() }?.takeIf { it.isNotEmpty() }
}

/** Reads the rows of delimited text as its [layout] says (ADR 0067 M9), whatever it is for. */
internal class LaidOutText(
    private val layout: FileLayout,
) {
    /** Hands every row of [content] to [take], which makes it: a short one is refused there. */
    fun forEachRow(
        content: ByteArray,
        take: (row: () -> LaidOutRow) -> Unit,
    ) {
        val text = StatementLines.decode(content, Charset.forName(layout.encoding.charsetName))
        val records =
            DelimitedText(text, layout.delimiter.character)
                .records(layout.skipLines, layout.footerLines)
                .iterator()
        val places = places(records)
        records.forEach { record -> take { LaidOutRow(record, places) } }
    }

    /** The number [cell] writes, null when it is none. */
    fun number(cell: String): BigDecimal? {
        val ungrouped = layout.groupSeparator?.let { cell.replace(it, "") } ?: cell
        // A group separator of a space is often written as a no-break one.
        val plain =
            ungrouped.filterNot { it.isWhitespace() || it == NO_BREAK_SPACE }.let {
                if (layout.decimalSeparator == ".") it else it.replace(layout.decimalSeparator, ".")
            }
        return plain.takeIf { NUMBER.matches(it) }?.let(::BigDecimal)
    }

    /** Where each meaning stands, from the header line or from the layout's own positions. */
    private fun places(records: Iterator<DelimitedRecord>): Map<ColumnMeaning, Int> {
        if (!layout.hasHeader) {
            return layout.columns.associate { it.meaning to checkNotNull(it.position) - 1 }
        }
        if (!records.hasNext()) StatementLines.refuse(0, StatementFindingCode.COLUMN_MISSING)
        val header = records.next()
        val names = header.cells.map { it.trim() }
        return layout.columns.associate { column ->
            val name = checkNotNull(column.header).trim()
            val place = names.indexOf(name)
            if (place < 0 || place != names.lastIndexOf(name)) {
                StatementLines.refuse(header.line, StatementFindingCode.COLUMN_MISSING)
            }
            column.meaning to place
        }
    }

    private companion object {
        const val NO_BREAK_SPACE = '\u00A0'
        val NUMBER = Regex("[+-]?[0-9]{1,17}(?:\\.[0-9]{1,6})?")
    }
}
