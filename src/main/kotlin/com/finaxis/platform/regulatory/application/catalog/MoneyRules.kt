package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal

/**
 * The MONEY rule (#506 decision D): an object of exactly `amount` and `currency`. The
 * amount is a positive plain decimal string with at most the currency's minor-unit digits, within
 * its bounds, and the currency an ISO 4217 code that has minor units. The stored object is rebuilt
 * from the judged parts, so its text is canonical whatever the submitted field order.
 */
internal object MoneyRules {
    /** The canonical text of a MONEY value, or null when it is refused. */
    fun canonical(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
    ): String? {
        val unit = unit(value) ?: return null
        return amount(definition, value, unit.minorDigits)?.let { judged ->
            val node =
                JsonNodeFactory.instance
                    .objectNode()
                    .put("amount", judged.toPlainString())
                    .put("currency", unit.code)
            canonicalNode(node)
        }
    }

    /** The refusal text of a MONEY key. */
    fun describe(definition: RegulatoryParameterDefinition): String =
        "an object with a positive decimal amount in the currency's minor units and an ISO 4217 " +
            "currency code" + ParameterValueRules.boundsText(definition.minimum, definition.maximum)

    private fun unit(value: JsonNode): MoneyUnit? {
        val code =
            value.takeIf { it.isObject && it.size() == 2 }?.get("currency")?.textOrNull()
                ?: return null
        val minorDigits = IdentifierRules.currencyMinorDigits(code) ?: return null
        return MoneyUnit(code, minorDigits)
    }

    private fun amount(
        definition: RegulatoryParameterDefinition,
        value: JsonNode,
        minorDigits: Int,
    ): BigDecimal? =
        value
            .get("amount")
            ?.let(DecimalValueRules::decimalValue)
            ?.takeIf { it.signum() > 0 && it.scale() <= minorDigits }
            ?.takeIf {
                ParameterValueRules.withinBounds(it, definition.minimum, definition.maximum)
            }

    /** A currency code and its minor-unit digits, the frame of one MONEY value. */
    private class MoneyUnit(
        val code: String,
        val minorDigits: Int,
    )
}
