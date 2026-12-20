package com.finaxis.platform.segregation.engine

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * The status and body of one answer, reduced to what a differential compares (#514, decision L):
 * the probe value replaced by `<probe>`, and the volatile JSON fields (`request_id`, `instance`,
 * `timestamp`, `trace_id`, `span_id`) removed at every depth. Also the foreign-data test and the
 * problem `code` read for the not-exercised rule.
 */
object ResponseNormaliser {
    /** The text that stands for the probe value in a normalised body. */
    const val PROBE_MARK = "<probe>"

    private val VOLATILE = setOf("request_id", "instance", "timestamp", "trace_id", "span_id")

    /**
     * The headers an oracle reads: those that carry a resource's address or a download's name
     * (`Location`, `Content-Disposition`, `Link`). Every other header is volatile or framework
     * noise (`Date`, `X-Request-Id`, `Content-Length`, cache headers), so it is left out.
     */
    val CONTENT_HEADERS: Set<String> = setOf("location", "content-disposition", "link")

    /**
     * `"<status>\n<headers>\n<body>"` of [answer], with [probeValue] replaced and volatile fields
     * removed.
     */
    fun normalise(
        answer: Exchange,
        probeValue: String,
        mapper: JsonMapper,
    ): String {
        val replaced = answer.body.replace(probeValue, PROBE_MARK)
        val text = if (isJson(answer.contentType)) canonical(replaced, mapper) else replaced
        val headers = headerText(answer.headers).replace(probeValue, PROBE_MARK)
        return "${answer.status}\n$headers\n$text"
    }

    /**
     * The text of an answer that the foreign-data oracle reads: its [CONTENT_HEADERS] and the body
     * with the volatile fields removed, and nothing else replaced. The probe value stays, because
     * an answer that carries the id the caller asked for in its data is a leak, whereas its echo
     * in `instance` is not.
     */
    fun visibleText(
        contentType: String?,
        headers: Map<String, String>,
        body: String,
        mapper: JsonMapper,
    ): String {
        val text = if (isJson(contentType)) canonical(body, mapper) else body
        return "${headerText(headers)}\n$text"
    }

    /** The headers as `name: value` lines, sorted by name. */
    private fun headerText(headers: Map<String, String>): String =
        headers.entries
            .filter { it.key.lowercase() in CONTENT_HEADERS }
            .sortedBy { it.key.lowercase() }
            .joinToString("\n") { "${it.key.lowercase()}: ${it.value}" }

    /** Whether the lower-cased [body] contains any of [markers] (which are lower-cased). */
    fun namesForeignData(
        body: String,
        markers: Set<String>,
    ): Boolean {
        val lowered = body.lowercase()
        return markers.any { lowered.contains(it) }
    }

    /** The `code` of a JSON problem body, or null when the body is not one. */
    fun problemCode(
        body: String,
        mapper: JsonMapper,
    ): String? = problemField(body, "code", mapper)

    /** The string [field] of a JSON problem body, or null when the body has no such string. */
    fun problemField(
        body: String,
        field: String,
        mapper: JsonMapper,
    ): String? =
        parse(body, mapper)
            ?.path(field)
            ?.takeIf { it.isString }
            ?.asString()

    private fun isJson(contentType: String?): Boolean = contentType?.contains("json") == true

    private fun canonical(
        text: String,
        mapper: JsonMapper,
    ): String {
        val tree = parse(text, mapper) ?: return text
        return mapper.writeValueAsString(strip(tree))
    }

    private fun parse(
        text: String,
        mapper: JsonMapper,
    ): JsonNode? =
        try {
            mapper.readTree(text)
        } catch (_: JacksonException) {
            null
        }

    /** The tree without the volatile fields, at every depth. */
    private fun strip(node: JsonNode): JsonNode {
        if (node is ObjectNode) {
            VOLATILE.forEach { node.remove(it) }
            node.properties().forEach { strip(it.value) }
        } else {
            node.forEach { strip(it) }
        }
        return node
    }
}
