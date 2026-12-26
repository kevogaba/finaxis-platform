package com.finaxis.platform.member.domain

/** Why a file is not readable as CSV at all. */
class MalformedCsvException(
    val row: Int,
) : RuntimeException("Malformed CSV at record $row")

/**
 * A small RFC 4180 reader for the member import (#549): comma separated, cells may be quoted and a
 * quoted cell may hold commas, line breaks and doubled quotes; records end with CRLF or LF; a
 * leading byte-order mark is ignored. It refuses a quote inside an unquoted cell, text after a
 * closing quote and a quote that is never closed.
 *
 * Records are handed over one at a time and none is kept, because a file of the allowed size can
 * hold millions of them.
 */
object ImportCsv {
    private const val QUOTE = '"'
    private const val SEPARATOR = ','
    private const val BOM = '\uFEFF'

    /**
     * The most cells a record is handed over with, far more than any record type has columns. A
     * later cell that states something takes the last one's place, so that it is still seen.
     */
    const val MAX_CELLS = 64

    /**
     * Hands [onRecord] each record of [text] that holds something, with its number counted from 1
     * over every record, blank ones included.
     */
    fun parse(
        text: String,
        onRecord: (Int, List<String>) -> Unit,
    ) = Reader(text.removePrefix(BOM.toString()), onRecord).read()

    private class Reader(
        private val text: String,
        private val onRecord: (Int, List<String>) -> Unit,
    ) {
        private val cells = ArrayList<String>(MAX_CELLS)
        private var records = 0
        private var position = 0

        // Whether the record holds something; kept as cells arrive so that ending a record
        // allocates nothing, whatever the JIT does.
        private var states = false

        fun read() {
            while (position < text.length) {
                add(if (text[position] == QUOTE) quoted() else plain())
                endOfCell()
            }
            // A trailing separator states one more, empty, cell.
            if (cells.isNotEmpty()) {
                add("")
                endRecord()
            }
        }

        private fun add(cell: String) {
            val blank = cell.isBlank()
            states = states || !blank
            if (cells.size < MAX_CELLS) {
                cells += cell
            } else if (!blank) {
                cells[MAX_CELLS - 1] = cell
            }
        }

        private fun plain(): String {
            val start = position
            while (position < text.length && text[position] !in SEPARATORS) {
                if (text[position] == QUOTE) malformed()
                position++
            }
            return text.substring(start, position)
        }

        private fun quoted(): String {
            val cell = StringBuilder()
            position++
            while (true) {
                if (position >= text.length) malformed()
                val char = text[position++]
                if (char != QUOTE) {
                    cell.append(char)
                } else if (position < text.length && text[position] == QUOTE) {
                    cell.append(QUOTE)
                    position++
                } else {
                    if (position < text.length && text[position] !in SEPARATORS) malformed()
                    return cell.toString()
                }
            }
        }

        private fun endOfCell() {
            if (position >= text.length) {
                endRecord()
                return
            }
            val char = text[position++]
            if (char == SEPARATOR) return
            if (char == '\r' && position < text.length && text[position] == '\n') position++
            endRecord()
        }

        private fun endRecord() {
            records++
            if (states) onRecord(records, cells.toList())
            states = false
            cells.clear()
        }

        private fun malformed(): Nothing = throw MalformedCsvException(records + 1)
    }

    private val SEPARATORS = setOf(SEPARATOR, '\r', '\n')
}
