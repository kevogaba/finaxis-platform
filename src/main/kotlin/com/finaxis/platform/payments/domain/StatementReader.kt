package com.finaxis.platform.payments.domain

import java.time.LocalDate

/** The days a statement covers, both included. */
data class StatementPeriod(
    val from: LocalDate,
    val to: LocalDate,
) {
    /** Whether [day] is one of them. */
    operator fun contains(day: LocalDate): Boolean = !day.isBefore(from) && !day.isAfter(to)
}

/**
 * Reads a statement file (ADR 0067 M9). It is whole or refused: one bad line, or one booked outside
 * the [StatementPeriod] stated with the file, and no line of it is used.
 */
object StatementReader {
    /** The most findings one refusal lists. */
    const val MAX_FINDINGS = 100

    /** What [content] says, in [format] and, for `CSV`, as [layout] says. */
    fun read(
        content: ByteArray,
        format: FileFormat,
        layout: FileLayout?,
        currencyCode: String,
        period: StatementPeriod,
    ): StatementReading {
        val reading =
            try {
                when (format) {
                    FileFormat.CSV -> {
                        CsvStatementReader(checkNotNull(layout), currencyCode).read(content)
                    }

                    FileFormat.CAMT_053 -> {
                        CamtStatementReader(currencyCode).read(content)
                    }

                    FileFormat.MT940 -> {
                        Mt940StatementReader(currencyCode).read(content)
                    }
                }
            } catch (unreadable: UnreadableStatementException) {
                return refused(listOf(unreadable.finding))
            }
        val outside =
            reading.entries
                .filter { it.key.bookedOn !in period }
                .map { StatementFinding(it.line, StatementFindingCode.OUTSIDE_PERIOD) }
        val balance =
            reading.closingBalance
                ?.takeUnless { PaymentAmounts.fits(it.abs(), currencyCode) }
                ?.let { StatementFinding(0, StatementFindingCode.AMOUNT_INVALID) }
        val findings =
            (reading.findings + outside + listOfNotNull(balance)).sortedBy { it.line }
        return if (findings.isEmpty()) {
            reading.copy(entries = numbered(reading.entries))
        } else {
            refused(findings.take(MAX_FINDINGS))
        }
    }

    private fun refused(findings: List<StatementFinding>) =
        StatementReading(emptyList(), null, findings)

    /** Tells equal lines apart by their order in the file. */
    private fun numbered(entries: List<StatementEntry>): List<StatementEntry> {
        val seen = HashMap<StatementLineKey, Int>()
        return entries.map { it.copy(occurrence = seen.merge(it.key, 1, Int::plus) ?: 1) }
    }
}
