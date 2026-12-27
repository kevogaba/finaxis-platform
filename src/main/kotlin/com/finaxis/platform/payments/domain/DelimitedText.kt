package com.finaxis.platform.payments.domain

/** A record of delimited text and the line of the file it starts on, counted from 1. */
internal data class DelimitedRecord(
    val line: Int,
    val cells: List<String>,
)

/**
 * Reads delimited text (ADR 0067 M9): a cell may be quoted with a double quote and then hold the
 * delimiter, line breaks and doubled quotes. Whole lines are left out at each end before anything
 * is read, for a provider writes a heading and totals there that are not records. A quote in the
 * middle of an unquoted cell is text.
 */
internal class DelimitedText(
    private val text: String,
    private val delimiter: Char,
) {
    private var position = 0
    private var line = 1

    /** The records after the first [skipLines] and before the last [footerLines] lines. */
    fun records(
        skipLines: Int,
        footerLines: Int,
    ): Sequence<DelimitedRecord> {
        repeat(skipLines) { skipLine() }
        val end = maxOf(position, endWithout(footerLines))
        return sequence {
            while (position < end) {
                val start = line
                val cells = record(end)
                if (cells.any { it.isNotBlank() }) yield(DelimitedRecord(start, cells))
            }
        }
    }

    private fun record(end: Int): List<String> {
        val cells = ArrayList<String>()
        while (true) {
            cells += if (position < end && text[position] == QUOTE) quoted(end) else plain(end)
            if (position >= end) return cells
            val separator = text[position]
            if (separator != delimiter) {
                skipBreak()
                return cells
            }
            position++
            if (cells.size > MAX_CELLS) StatementLines.unreadable(line)
        }
    }

    private fun plain(end: Int): String {
        val start = position
        while (position < end && !endsCell(text[position])) position++
        return text.substring(start, position)
    }

    private fun quoted(end: Int): String {
        val start = line
        val cell = StringBuilder()
        position++
        while (position < end) {
            val char = text[position++]
            when {
                char != QUOTE -> {
                    if (char == '\n') line++
                    cell.append(char)
                }

                position < end && text[position] == QUOTE -> {
                    cell.append(QUOTE)
                    position++
                }

                position >= end || endsCell(text[position]) -> {
                    return cell.toString()
                }

                else -> {
                    StatementLines.unreadable(start)
                }
            }
        }
        StatementLines.unreadable(start)
    }

    private fun endsCell(char: Char) = char == delimiter || char == '\n' || char == '\r'

    private fun skipLine() {
        while (position < text.length && text[position] != '\n' && text[position] != '\r') {
            position++
        }
        skipBreak()
    }

    private fun skipBreak() {
        if (position < text.length && text[position] == '\r') position++
        if (position < text.length && text[position] == '\n') position++
        line++
    }

    /** Where the last [lines] lines begin; blank lines at the very end are not counted. */
    private fun endWithout(lines: Int): Int {
        var end = withoutBlankLines(text.length)
        repeat(lines) { end = withoutBlankLines(lineStart(end)) }
        return end
    }

    /** The end of the last line before [from] that holds something, with its empty cells. */
    private fun withoutBlankLines(from: Int): Int {
        var end = from
        while (end > 0) {
            val start = lineStart(end)
            if (text.substring(start, end).isNotBlank()) return end
            end = maxOf(start - 1, 0)
        }
        return end
    }

    private fun lineStart(end: Int): Int = text.lastIndexOfAny(BREAKS, end - 1) + 1

    private companion object {
        const val QUOTE = '"'
        const val MAX_CELLS = 200
        val BREAKS = charArrayOf('\n', '\r')
    }
}
