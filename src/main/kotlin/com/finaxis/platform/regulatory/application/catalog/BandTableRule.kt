package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/**
 * One band of a provision table (#506 decision B): days past due from [fromDay] to
 * [toDay] inclusive, at [ratePct] percent. A null [toDay] is the open-ended final band.
 */
data class ProvisionBand(
    val fromDay: Int,
    val toDay: Int?,
    val ratePct: BigDecimal,
)

/**
 * The value rule of a band table (#506 decision B). No storage type or v1 key uses it
 * yet: the first band-table key's epic adds the `BAND_TABLE` type with its migration and calls
 * [check]. A table is an array of 1 to [MAXIMUM_BANDS] objects, each with exactly `from_day` (a
 * whole day from 0 to [Int.MAX_VALUE]), `to_day` (a whole day not before `from_day`, or `null`) and
 * `rate_pct` (a PERCENT decimal string). The bands start at day 0, run contiguously, end in one
 * open-ended band and never lower their rate. A day and a rate are judged by the INTEGER and
 * PERCENT rules themselves, so the canonical text agrees with them.
 */
object BandTableRule {
    /** The most bands one table holds. */
    const val MAXIMUM_BANDS = 20

    /**
     * Checks [value] as a band table of the key [parameterKey]. An accepted table carries its
     * canonical JSON text. A refused one carries [RegulatoryParameterErrors.BAND_TABLE_INVALID] and
     * a detail naming the key and the broken rule, never a submitted value. The row count is read
     * before any band, so a long array costs nothing to refuse.
     */
    fun check(
        parameterKey: String,
        value: JsonNode,
    ): ValueCheck {
        if (!value.isArray || value.size() !in 1..MAXIMUM_BANDS) {
            return refusal("$parameterKey must be a JSON array of 1 to $MAXIMUM_BANDS bands.")
        }
        val judged = value.map(::judgeBand)
        val malformed = judged.indexOfFirst { it == null }
        if (malformed >= 0) {
            return refusal(
                "$parameterKey band ${malformed + 1} must be an object of exactly from_day, " +
                    "to_day and rate_pct, each valid.",
            )
        }
        val bands = judged.filterNotNull()
        return BandOrdering.firstBreak(parameterKey, bands)?.let(::refusal)
            ?: ValueCheck.Accepted(canonical(bands))
    }

    /**
     * The bands of an accepted canonical table, in order. Throws [IllegalArgumentException] when
     * [canonicalJson] is not canonical JSON; the message names nothing of the text.
     */
    fun bands(canonicalJson: String): List<ProvisionBand> {
        val table =
            requireNotNull(CanonicalJson.parseOrNull(canonicalJson)) { NOT_A_BAND_TABLE }
        val checked = check(BAND_TABLE_KEY, table)
        require(checked is ValueCheck.Accepted && checked.canonicalJson == canonicalJson) {
            NOT_A_BAND_TABLE
        }
        return table.map { band ->
            ProvisionBand(
                fromDay = band.get(FROM_DAY).intValue(),
                toDay = band.get(TO_DAY).takeUnless { it.isNull }?.intValue(),
                ratePct = BigDecimal(band.get(RATE_PCT).asText()),
            )
        }
    }

    /** The band an object of exactly the three fields, each valid, states; null otherwise. */
    private fun judgeBand(band: JsonNode): ProvisionBand? {
        val shaped = band.isObject && band.size() == BAND_FIELDS.size && BAND_FIELDS.all(band::has)
        val fromDay = if (shaped) wholeDay(band.get(FROM_DAY)) else null
        val rate = if (fromDay != null) ratePct(band.get(RATE_PCT)) else null
        return when {
            fromDay == null || rate == null -> {
                null
            }

            band.get(TO_DAY).isNull -> {
                ProvisionBand(fromDay, null, rate)
            }

            else -> {
                wholeDay(band.get(TO_DAY))
                    ?.takeIf { it >= fromDay }
                    ?.let { ProvisionBand(fromDay, it, rate) }
            }
        }
    }

    /** The canonical JSON text of an accepted table: fields sorted, rates as decimal strings. */
    private fun canonical(bands: List<ProvisionBand>): String {
        val table = JsonNodeFactory.instance.arrayNode()
        bands.forEach { band ->
            val node = table.addObject()
            node.put(FROM_DAY, band.fromDay)
            if (band.toDay == null) {
                node.putNull(TO_DAY)
            } else {
                node.put(TO_DAY, band.toDay)
            }
            node.put(RATE_PCT, band.ratePct.toPlainString())
        }
        return CanonicalJson.write(table)
    }
}

private const val FROM_DAY = "from_day"
private const val TO_DAY = "to_day"
private const val RATE_PCT = "rate_pct"
private const val BAND_TABLE_KEY = "band_table"
private const val NOT_A_BAND_TABLE = "A band table is canonical JSON."
private val BAND_FIELDS = setOf(FROM_DAY, TO_DAY, RATE_PCT)

// A rule carrier for from_day and to_day, not a catalogue key: it judges days, stores nothing.

/** A day past due, judged by the INTEGER rule with the bounds of an `Int` day. */
private val DAY =
    RegulatoryParameterDefinition(
        key = FROM_DAY,
        valueType = RegulatoryParameterValueType.INTEGER,
        unit = "day",
        owningEpic = "E6",
        description = "A whole day past due in a band table.",
        citationForms = setOf(CitationForm.INSTRUMENT),
        minimum = BigDecimal.ZERO,
        maximum = BigDecimal(Int.MAX_VALUE),
    )

// A rule carrier for rate_pct, not a catalogue key: it judges the rate, nothing is stored.

/** A band's rate, judged by the PERCENT rule with its default bounds of zero to one hundred. */
private val RATE =
    RegulatoryParameterDefinition(
        key = RATE_PCT,
        valueType = RegulatoryParameterValueType.PERCENT,
        unit = "percent",
        owningEpic = "E6",
        description = "A band's provision rate.",
        citationForms = setOf(CitationForm.INSTRUMENT),
    )

private fun refusal(detail: String): ValueCheck.Refused =
    ValueCheck.Refused(RegulatoryParameterErrors.BAND_TABLE_INVALID, detail)

/** The day of an accepted whole-day node, or null when [node] is missing or refused. */
private fun wholeDay(node: JsonNode?): Int? =
    node
        ?.takeIf { ParameterValueRules.check(DAY, it) is ValueCheck.Accepted }
        ?.intValue()

/** The canonical decimal of an accepted PERCENT node, or null when [node] is refused. */
private fun ratePct(node: JsonNode?): BigDecimal? =
    node
        ?.takeIf { ParameterValueRules.check(RATE, it) is ValueCheck.Accepted }
        ?.let(DecimalValueRules::decimalValue)

/** The ordering rules of a band table, each naming the break it finds (#506, decision B). */
private object BandOrdering {
    /** The detail of the first rule the bands break, in rule order, or null when none breaks. */
    fun firstBreak(
        parameterKey: String,
        bands: List<ProvisionBand>,
    ): String? =
        when {
            bands.first().fromDay != 0 -> {
                "$parameterKey must start its first band at day 0."
            }

            else -> {
                contiguityBreak(parameterKey, bands) ?: openEndedBreak(parameterKey, bands)
                    ?: finalBreak(parameterKey, bands) ?: rateBreak(parameterKey, bands)
            }
        }

    /**
     * The first seam whose band ends before the day its successor starts, over every seam that
     * follows a band with an end. An open-ended band has no end to judge, so its seam is left to
     * [openEndedBreak].
     */
    private fun contiguityBreak(
        parameterKey: String,
        bands: List<ProvisionBand>,
    ): String? =
        bands.zipWithNext().firstNotNullOfOrNull { (before, after) ->
            when {
                before.toDay == null -> {
                    null
                }

                // Long arithmetic so the largest day cannot wrap around to a valid successor.
                before.toDay.toLong() + 1 != after.fromDay.toLong() -> {
                    "$parameterKey bands must be contiguous: each band starts the day after " +
                        "the previous one ends."
                }

                else -> {
                    null
                }
            }
        }

    /** A band that is open-ended but is not the final band. */
    private fun openEndedBreak(
        parameterKey: String,
        bands: List<ProvisionBand>,
    ): String? =
        if (bands.dropLast(1).any { it.toDay == null }) {
            "$parameterKey may leave only its final band open-ended."
        } else {
            null
        }

    private fun finalBreak(
        parameterKey: String,
        bands: List<ProvisionBand>,
    ): String? =
        if (bands.last().toDay != null) {
            "$parameterKey must end in an open-ended band."
        } else {
            null
        }

    private fun rateBreak(
        parameterKey: String,
        bands: List<ProvisionBand>,
    ): String? =
        if (bands.zipWithNext().any { (before, after) -> after.ratePct < before.ratePct }) {
            "$parameterKey rates must never decrease from one band to the next."
        } else {
            null
        }
}
