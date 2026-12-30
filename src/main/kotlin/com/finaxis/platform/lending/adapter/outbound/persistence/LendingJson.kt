package com.finaxis.platform.lending.adapter.outbound.persistence

import org.jooq.JSONB
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.LocalDate

/** The module's own mapper for stored trees: the API's JSON settings decide nothing here. */
internal val lendingJson: JsonMapper = JsonMapper.builder().build()

internal fun json(node: JsonNode): JSONB = JSONB.valueOf(lendingJson.writeValueAsString(node))

internal fun tree(stored: JSONB): JsonNode = lendingJson.readTree(stored.data())

internal fun JsonNode.text(name: String): String =
    checkNotNull(get(name)?.stringValue()) { "A stored value has no '$name'." }

internal fun JsonNode.textOrNull(name: String): String? = get(name)?.stringValue()

internal fun JsonNode.number(name: String): BigDecimal = text(name).toBigDecimal()

internal fun JsonNode.numberOrNull(name: String): BigDecimal? = textOrNull(name)?.toBigDecimal()

internal fun JsonNode.count(name: String): Int =
    checkNotNull(get(name)) { "A stored value has no '$name'." }.intValue()

internal fun JsonNode.flag(name: String): Boolean =
    checkNotNull(get(name)) { "A stored value has no '$name'." }.booleanValue()

internal fun JsonNode.date(name: String): LocalDate = LocalDate.parse(text(name))

internal fun JsonNode.items(name: String): List<JsonNode> =
    checkNotNull(get(name)) { "A stored value has no '$name'." }.values().toList()
