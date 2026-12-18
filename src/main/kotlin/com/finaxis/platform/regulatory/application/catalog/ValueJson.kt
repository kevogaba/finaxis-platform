package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory

/** The canonical JSON text of [node], whose type the value rule has already judged (#506). */
internal fun canonicalNode(node: JsonNode): String = CanonicalJson.write(node)

/** The canonical JSON text of a JSON string holding [text]. */
internal fun quotedText(text: String): String =
    canonicalNode(JsonNodeFactory.instance.textNode(text))

/** The canonical JSON text of an array of [items], in the order given. */
internal fun arrayOfText(items: List<String>): String {
    val array = JsonNodeFactory.instance.arrayNode()
    items.forEach { array.add(it) }
    return canonicalNode(array)
}

/** The text of a JSON string, or null for any other node. */
internal fun JsonNode.textOrNull(): String? = takeIf { it.isTextual }?.asText()

/** The strings of a JSON array, or null when this node is not an array of JSON strings. */
internal fun JsonNode.textItems(): List<String>? =
    if (isArray && all { it.isTextual }) map { it.asText() } else null
