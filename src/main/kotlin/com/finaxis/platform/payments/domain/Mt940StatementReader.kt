package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import kotlin.math.abs

/**
 * Reads a SWIFT MT940 statement (ADR 0067 M9). Each field `:61:` is one line, and the `:86:` that
 * follows it its details. A file may hold several messages, for a long statement is sent in parts.
 */
internal class Mt940StatementReader(
    private val currencyCode: String,
) {
    private val collector = LineCollector<StatementEntry>()
    private var closing: BigDecimal? = null

    /** Everything [content] says. */
    fun read(content: ByteArray): StatementReading {
        val fields = fields(StatementLines.decode(content, Charsets.UTF_8))
        if (fields.none { it.tag == OPENING }) StatementLines.unreadable()
        fields.forEachIndexed { index, field ->
            when (field.tag) {
                OPENING, "60M" -> {
                    requireCurrency(field)
                }

                "25" -> {
                    collector.account(field.value)
                }

                "61" -> {
                    val details = fields.getOrNull(index + 1)?.takeIf { it.tag == "86" }?.value
                    collector.collect { entry(field, details) }
                }

                "62F" -> {
                    closing = balance(field)
                }
            }
        }
        return collector.reading(closing)
    }

    private fun fields(text: String): List<Field> {
        val fields = ArrayList<Field>()
        text.lineSequence().forEachIndexed { index, line ->
            val start = FIELD.find(line)
            when {
                start != null -> {
                    val value = line.substring(start.range.last + 1)
                    fields += Field(index + 1, start.groupValues[1], value)
                }

                // The end of a message; what follows is the header of the next one.
                line.startsWith("-") || line.startsWith("{") -> {
                    fields += Field(index + 1, "", "")
                }

                fields.isNotEmpty() -> {
                    val last = fields.removeLast()
                    fields += last.copy(value = last.value + "\n" + line)
                }
            }
        }
        return fields
    }

    private fun entry(
        field: Field,
        details: String?,
    ): StatementEntry {
        val parts =
            LINE.matchAt(field.value, 0)?.groups
                ?: StatementLines.refuse(field.line, StatementFindingCode.FILE_UNREADABLE)
        val valueDate =
            shortDate(checkNotNull(parts["value"]).value)
                ?: StatementLines.refuse(field.line, StatementFindingCode.DATE_INVALID)
        val bookedOn =
            parts["entry"]?.value?.let {
                nearest(it, valueDate)
                    ?: StatementLines.refuse(field.line, StatementFindingCode.DATE_INVALID)
            }
        val references = parts["references"]?.value.orEmpty()
        return StatementLines.entry(
            line = field.line,
            bookedOn = bookedOn ?: valueDate,
            valueDate = valueDate,
            direction = direction(checkNotNull(parts["mark"]).value),
            amount = amount(checkNotNull(parts["amount"]).value),
            currencyCode = currencyCode,
            // The bank's own reference is the unique one; the customer's may be missing.
            reference =
                references.substringAfter("//", "").ifBlank {
                    references.substringBefore("//").takeUnless { it.trim() == NO_REFERENCE }
                },
            text =
                StatementText(
                    details = StatementLines.text(details ?: parts["more"]?.value),
                ),
        )
    }

    /** A reversed credit is money that left, and a reversed debit money that came back. */
    private fun direction(mark: String): StatementDirection =
        if (mark == "C" || mark == "RD") StatementDirection.IN else StatementDirection.OUT

    private fun requireCurrency(field: Field) {
        val parts = BALANCE.matchAt(field.value, 0) ?: StatementLines.unreadable(field.line)
        if (parts.groups["currency"]?.value != currencyCode) {
            StatementLines.refuse(field.line, StatementFindingCode.CURRENCY_OTHER)
        }
    }

    private fun balance(field: Field): BigDecimal? =
        BALANCE.matchAt(field.value, 0)?.let { parts ->
            val amount = amount(checkNotNull(parts.groups["amount"]).value)
            if (parts.groups["mark"]?.value == "D") amount.negate() else amount
        }

    /** `1234,5` or `1234,`: the comma is always there. */
    private fun amount(text: String): BigDecimal =
        BigDecimal(text.replace(',', '.').removeSuffix("."))

    private fun shortDate(text: String): LocalDate? =
        dateOf(CENTURY + text.take(2).toInt(), text.drop(2))

    /** The day `MMDD` nearest to [valueDate], for a booking may fall in the next or last year. */
    private fun nearest(
        text: String,
        valueDate: LocalDate,
    ): LocalDate? =
        (valueDate.year - 1..valueDate.year + 1)
            .mapNotNull { dateOf(it, text) }
            .minByOrNull { abs(it.toEpochDay() - valueDate.toEpochDay()) }

    private fun dateOf(
        year: Int,
        monthAndDay: String,
    ): LocalDate? =
        try {
            LocalDate.of(year, monthAndDay.take(2).toInt(), monthAndDay.drop(2).toInt())
        } catch (_: DateTimeException) {
            null
        }

    /** A field, the line it starts on, and its text with the lines that continue it. */
    private data class Field(
        val line: Int,
        val tag: String,
        val value: String,
    )

    private companion object {
        const val OPENING = "60F"
        const val NO_REFERENCE = "NONREF"
        const val CENTURY = 2000
        val FIELD = Regex("^:([0-9]{2}[A-Z]?):")
        val LINE =
            Regex(
                "(?<value>[0-9]{6})(?<entry>[0-9]{4})?(?<mark>R?[CD])[A-Z]?" +
                    "(?<amount>[0-9]{1,14},[0-9]{0,3})[A-Z][A-Z0-9]{3}" +
                    "(?<references>[^\n]*)(?:\n(?<more>[^\n]*))?",
            )
        val BALANCE =
            Regex("(?<mark>[CD])[0-9]{6}(?<currency>[A-Z]{3})(?<amount>[0-9]{1,14},[0-9]{0,3})")
    }
}
