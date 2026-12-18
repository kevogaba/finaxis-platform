package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.JsonNode
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.math.BigDecimal

/**
 * Converts a canonical parameter value into the plain values the configuration change recorder
 * takes (the #509 plan, decision O; the change rows of #504). Text, booleans, integers and decimals
 * keep their type;
 * objects come out with their fields in sorted order, so the change row is the same whatever order
 * the database returned them in. A value is never named in a refusal.
 */
object JsonValues {
    private const val OUT_OF_RANGE = "A JSON integer is out of range."
    private const val UNSUPPORTED = "Unsupported JSON value."

    /**
     * Returns [node] as a plain value: a string, a boolean, a `Long`, a [BigDecimal], null, a list
     * or a map. Throws [IllegalArgumentException] for an integer beyond the `Long` range, with a
     * message that holds none of the number.
     */
    fun toPlain(node: JsonNode): Any? =
        when {
            node.isNull || node.isMissingNode -> null
            node.isTextual -> node.textValue()
            node.isBoolean -> node.booleanValue()
            node.isIntegralNumber -> integer(node)
            node.isNumber -> node.decimalValue()
            node.isArray -> node.map { toPlain(it) }
            node.isObject -> sortedMap(node)
            else -> throw IllegalArgumentException(UNSUPPORTED)
        }

    /**
     * Returns the change-row value of one parameter: its storage [valueType] (the enum), its
     * plain [canonicalValueJson] value and its [sourceCitation], under the keys `value_type`,
     * `value` and `source_citation`. Throws [IllegalStateException] when [canonicalValueJson] is
     * not canonical JSON, which the catalogue has already ruled out.
     */
    fun citedValue(
        valueType: RegulatoryParameterValueType,
        canonicalValueJson: String,
        sourceCitation: String,
    ): Map<String, Any?> {
        val value = toPlain(checkNotNull(CanonicalJson.parseOrNull(canonicalValueJson)))
        return linkedMapOf(
            "value_type" to valueType,
            "value" to value,
            "source_citation" to sourceCitation,
        )
    }

    private fun integer(node: JsonNode): Long {
        require(node.canConvertToLong()) { OUT_OF_RANGE }
        return node.longValue()
    }

    private fun sortedMap(node: JsonNode): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        node
            .fieldNames()
            .asSequence()
            .sorted()
            .forEach { map[it] = toPlain(node.get(it)) }
        return map
    }
}
