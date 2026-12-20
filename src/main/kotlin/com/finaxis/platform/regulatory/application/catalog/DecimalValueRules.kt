package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/**
 * The decimal rules (#506 decision C): DECIMAL and PERCENT are plain decimal strings,
 * never JSON numbers, so the stored text is exact across readers. Each is canonicalised by removing
 * trailing zeros, and zero is always `"0"`. Scale is checked on that canonical value, so
 * `8.0000000` is the value `8`. A MONEY amount is read here too, through [decimalValue]. A PERCENT
 * key with only one bound set takes the other from the percentage range, 0 or 100, so a narrowed
 * minimum or maximum never admits a value above 100 or below 0 on the open side.
 */
internal object DecimalValueRules {
    /** The most places a DECIMAL value keeps after the point. */
    const val DECIMAL_SCALE = 6

    /** The most places a PERCENT value keeps after the point. */
    const val PERCENT_SCALE = 4

    private val DECIMAL_TEXT = Regex("-?[0-9]{1,20}(\\.[0-9]+)?")
    private val HUNDRED = BigDecimal("100")

    /** The canonical text of a DECIMAL or PERCENT value, or null when it is refused. */
    fun canonical(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        if (definition.valueType == RegulatoryParameterValueType.PERCENT) {
            percent(definition, value)
        } else {
            decimal(definition, value)
        }

    /** The refusal text of a DECIMAL or PERCENT key. */
    fun describe(definition: RegulatoryParameterDefinition): String =
        if (definition.valueType == RegulatoryParameterValueType.PERCENT) {
            "a decimal string of at most $PERCENT_SCALE decimal places" +
                ParameterValueRules.boundsText(
                    definition.minimum ?: BigDecimal.ZERO,
                    definition.maximum ?: HUNDRED,
                )
        } else {
            "a decimal string of at most 20 integer digits and $DECIMAL_SCALE decimal places" +
                ParameterValueRules.boundsText(definition.minimum, definition.maximum)
        }

    /**
     * The canonical decimal of a JSON string holding a plain decimal, or null for any other node.
     * Shared with [MoneyRules], which applies its own scale to the same reading.
     */
    internal fun decimalValue(value: JsonNode): BigDecimal? {
        val text = value.textOrNull() ?: return null
        return if (DECIMAL_TEXT.matches(text)) canonicalDecimal(BigDecimal(text)) else null
    }

    private fun decimal(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        decimalValue(value)
            ?.takeIf { it.scale() <= DECIMAL_SCALE }
            ?.takeIf {
                ParameterValueRules.withinBounds(it, definition.minimum, definition.maximum)
            }?.let { quotedText(it.toPlainString()) }

    private fun percent(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? =
        decimalValue(value)
            ?.takeIf { it.scale() <= PERCENT_SCALE }
            ?.takeIf {
                ParameterValueRules.withinBounds(
                    it,
                    definition.minimum ?: BigDecimal.ZERO,
                    definition.maximum ?: HUNDRED,
                )
            }?.let { quotedText(it.toPlainString()) }

    private fun canonicalDecimal(number: BigDecimal): BigDecimal =
        if (number.signum() == 0) BigDecimal.ZERO else number.stripTrailingZeros()
}
