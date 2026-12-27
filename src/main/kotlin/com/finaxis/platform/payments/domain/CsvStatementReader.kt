package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.nio.charset.Charset
import java.text.ParsePosition
import java.time.DateTimeException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoField
import java.util.Locale

/**
 * Reads a statement in delimited text as its [layout] says (ADR 0067 M9). A line without the
 * money of a transaction (a balance carried forward) or with another status than the accepted ones
 * is passed over; anything else must be whole.
 */
internal class CsvStatementReader(
    private val layout: FileLayout,
    private val currencyCode: String,
) {
    private val dates =
        DateTimeFormatter.ofPattern(checkNotNull(layout.dateFormat), Locale.ENGLISH)
    private val balances = ArrayList<Movement>()

    /** Everything [content] says. */
    fun read(content: ByteArray): StatementReading {
        val text = StatementLines.decode(content, Charset.forName(layout.encoding.charsetName))
        val records =
            DelimitedText(text, layout.delimiter.character)
                .records(layout.skipLines, layout.footerLines)
                .iterator()
        val places = places(records)
        val collector = StatementCollector()
        records.forEach { record ->
            collector.collect { entry(Row(record, places)) }
        }
        return collector.reading(closingBalance())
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

    private fun entry(row: Row): StatementEntry? {
        if (row.has(ColumnMeaning.STATUS) && !accepts(row[ColumnMeaning.STATUS])) return null
        val signed = signedAmount(row) ?: return null
        val balance = row[ColumnMeaning.BALANCE]?.let(::number)
        balances += Movement(signed, balance)
        return StatementLines.entry(
            line = row.line,
            bookedOn = date(row, ColumnMeaning.BOOKED_DATE) ?: invalidDate(row),
            valueDate = date(row, ColumnMeaning.VALUE_DATE),
            direction =
                if (signed.signum() > 0) StatementDirection.IN else StatementDirection.OUT,
            amount = signed.abs(),
            currencyCode = currencyCode,
            reference = row[ColumnMeaning.REFERENCE],
            text =
                StatementText(
                    details = StatementLines.text(row[ColumnMeaning.DETAILS]),
                    counterparty = StatementLines.text(row[ColumnMeaning.COUNTERPARTY]),
                    memberNumber = StatementLines.memberNumber(row[ColumnMeaning.MEMBER_NUMBER]),
                ),
        )
    }

    /** A line that states no status was not accepted either. */
    private fun accepts(status: String?) = status != null && status in layout.acceptedStatuses

    /** What the line adds to the account, negative when paid; null when it moves nothing. */
    private fun signedAmount(row: Row): BigDecimal? =
        when (checkNotNull(layout.direction)) {
            AmountDirection.TWO_COLUMNS -> fromTwoColumns(row)
            AmountDirection.SIGNED -> amount(row, ColumnMeaning.AMOUNT)
            AmountDirection.CODE -> fromCode(row)
        }

    private fun fromTwoColumns(row: Row): BigDecimal? {
        val received = amount(row, ColumnMeaning.MONEY_IN)
        // Some providers write what was paid with a minus, in its own column too.
        val paid = amount(row, ColumnMeaning.MONEY_OUT)?.abs()
        if (received != null && (paid != null || received.signum() < 0)) {
            invalidAmount(row)
        }
        return received ?: paid?.negate()
    }

    private fun fromCode(row: Row): BigDecimal? =
        amount(row, ColumnMeaning.AMOUNT)?.let { amount ->
            if (amount.signum() < 0) invalidAmount(row)
            when (row[ColumnMeaning.DIRECTION]) {
                in layout.inCodes -> amount
                in layout.outCodes -> amount.negate()
                else -> refuse(row, StatementFindingCode.DIRECTION_INVALID)
            }
        }

    /** The number in a column, null when the cell is blank or says zero. */
    private fun amount(
        row: Row,
        meaning: ColumnMeaning,
    ): BigDecimal? =
        row[meaning]?.let { number(it) ?: invalidAmount(row) }?.takeIf { it.signum() != 0 }

    private fun number(cell: String): BigDecimal? {
        val ungrouped = layout.groupSeparator?.let { cell.replace(it, "") } ?: cell
        // A group separator of a space is often written as a no-break one.
        val plain =
            ungrouped.filterNot { it.isWhitespace() || it == NO_BREAK_SPACE }.let {
                if (layout.decimalSeparator == ".") it else it.replace(layout.decimalSeparator, ".")
            }
        return plain.takeIf { NUMBER.matches(it) }?.let(::BigDecimal)
    }

    private fun date(
        row: Row,
        meaning: ColumnMeaning,
    ): LocalDate? = row[meaning]?.let { parsed(it) ?: invalidDate(row) }

    /** The day [cell] names. A day the month does not have is not one, however Java rounds it. */
    private fun parsed(cell: String): LocalDate? =
        try {
            LocalDate.parse(cell, dates).takeIf { date ->
                val stated = dates.parseUnresolved(cell, ParsePosition(0))
                !stated.isSupported(ChronoField.DAY_OF_MONTH) ||
                    stated.getLong(ChronoField.DAY_OF_MONTH) == date.dayOfMonth.toLong()
            }
        } catch (_: DateTimeException) {
            null
        }

    /**
     * The balance after the newest line. A provider lists the oldest or the newest first, and the
     * first two neighbouring balances that add up tell which.
     */
    private fun closingBalance(): BigDecimal? {
        val stated = balances.filter { it.balance != null }
        if (stated.size != balances.size || stated.isEmpty()) return null
        if (stated.size == 1) return stated.single().balance
        return stated.zipWithNext().firstNotNullOfOrNull { (first, second) ->
            val ascends = first.after().compareTo(second.before()) == 0
            val descends = second.after().compareTo(first.before()) == 0
            when {
                ascends && !descends -> stated.last().balance
                descends && !ascends -> stated.first().balance
                else -> null
            }
        }
    }

    private fun invalidDate(row: Row): Nothing = refuse(row, StatementFindingCode.DATE_INVALID)

    private fun invalidAmount(row: Row): Nothing = refuse(row, StatementFindingCode.AMOUNT_INVALID)

    private fun refuse(
        row: Row,
        code: StatementFindingCode,
    ): Nothing = StatementLines.refuse(row.line, code)

    /** What a line moved and the balance the provider states after it. */
    private data class Movement(
        val signed: BigDecimal,
        val balance: BigDecimal?,
    ) {
        fun after(): BigDecimal = checkNotNull(balance)

        fun before(): BigDecimal = after() - signed
    }

    /** One record, by what its columns mean. */
    private class Row(
        private val record: DelimitedRecord,
        private val places: Map<ColumnMeaning, Int>,
    ) {
        val line = record.line

        init {
            if (places.values.any { it >= record.cells.size }) {
                StatementLines.refuse(line, StatementFindingCode.LINE_TOO_SHORT)
            }
        }

        fun has(meaning: ColumnMeaning): Boolean = meaning in places

        /** The trimmed cell, null when it is blank or the layout has no such column. */
        operator fun get(meaning: ColumnMeaning): String? =
            places[meaning]?.let { record.cells[it].trim() }?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val NO_BREAK_SPACE = '\u00A0'
        val NUMBER = Regex("[+-]?[0-9]{1,17}(?:\\.[0-9]{1,6})?")
    }
}
