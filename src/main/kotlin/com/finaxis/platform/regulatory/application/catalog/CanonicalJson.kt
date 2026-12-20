package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.StreamWriteFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The one strict reader and canonical writer of a regulatory parameter's JSON value (#506, ADR
 * 0060 D5). Parsing uses a private mapper, never the application's, so application configuration
 * cannot change what a value means. Duplicate fields and trailing tokens are refused, and decimals
 * are read as exact [java.math.BigDecimal] values rather than doubles.
 */
object CanonicalJson {
    /** The longest value text the catalogue accepts, in code points. */
    const val MAXIMUM_LENGTH = 4096

    private const val NOT_CANONICAL_JSON = "Parameter value is not canonical JSON."

    private val mapper: ObjectMapper =
        JsonMapper
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build()

    /**
     * Parses [text] into a tree, or returns null when it is blank, longer than [MAXIMUM_LENGTH],
     * malformed, carries a duplicate field or has trailing tokens. A number the reader or the
     * writer cannot represent (an exponent beyond its range, such as `1e999999999`, which Jackson
     * reports as a [NumberFormatException] whose message repeats the text) is malformed too, so
     * every tree returned here can be written by [write].
     */
    fun parseOrNull(text: String): JsonNode? {
        if (text.codePointCount(0, text.length) > MAXIMUM_LENGTH) return null
        return parseUncapped(text)
    }

    private fun parseUncapped(text: String): JsonNode? {
        if (text.isBlank()) return null
        return try {
            mapper.readTree(text).also { mapper.writeValueAsString(it) }
        } catch (_: JsonProcessingException) {
            null
        } catch (_: NumberFormatException) {
            null
        }
    }

    /**
     * Writes [node] compactly, with object fields sorted by name at every depth and array order
     * kept, so one input text has one canonical text. Equal numeric values with different scale
     * stay distinct (`1.5` and `1.50`, `1.0` and `1`); the type rules canonicalise decimals.
     * Throws [IllegalArgumentException] when the writer cannot represent a number in [node]; the
     * message names nothing of the number.
     */
    fun write(node: JsonNode): String =
        try {
            mapper.writeValueAsString(sorted(node))
        } catch (_: JsonProcessingException) {
            throw IllegalArgumentException(NOT_CANONICAL_JSON)
        } catch (_: NumberFormatException) {
            throw IllegalArgumentException(NOT_CANONICAL_JSON)
        }

    /**
     * Returns the canonical text of [text]. Throws [IllegalArgumentException] when [text] is not
     * a valid value; the message names nothing of the submitted text.
     */
    internal fun canonicalize(text: String): String {
        val node = parseOrNull(text) ?: throw IllegalArgumentException(NOT_CANONICAL_JSON)
        return write(node)
    }

    /**
     * Returns the canonical text of a value already stored in the database, the same as
     * [canonicalize] except that it skips the [MAXIMUM_LENGTH] input cap. PostgreSQL `jsonb` adds
     * a space after each `,` and `:`, so a value within the cap when it was written can read back
     * longer; the nesting limit and every other refusal still apply. Throws
     * [IllegalArgumentException] for text that is not valid JSON, with a message naming nothing of
     * the text.
     */
    internal fun canonicalizeStored(text: String): String {
        val node = parseUncapped(text) ?: throw IllegalArgumentException(NOT_CANONICAL_JSON)
        return write(node)
    }

    private fun sorted(node: JsonNode): JsonNode =
        when (node) {
            is ObjectNode -> sortedObject(node)
            is ArrayNode -> sortedArray(node)
            else -> node
        }

    private fun sortedObject(node: ObjectNode): ObjectNode {
        val out = JsonNodeFactory.instance.objectNode()
        node.fieldNames().asSequence().sorted().forEach { name ->
            out.set<JsonNode>(name, sorted(node.get(name)))
        }
        return out
    }

    private fun sortedArray(node: ArrayNode): ArrayNode {
        val out = JsonNodeFactory.instance.arrayNode()
        node.forEach { out.add(sorted(it)) }
        return out
    }
}
