package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.finaxis.platform.common.audit.ConfigurationValues
import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class JsonValuesTests {
    private fun plain(text: String): Any? =
        JsonValues.toPlain(checkNotNull(CanonicalJson.parseOrNull(text)))

    @Test
    fun `text becomes a string`() {
        assertEquals("en", plain("\"en\""))
    }

    @Test
    fun `boolean becomes a boolean`() {
        assertEquals(true, plain("true"))
    }

    @Test
    fun `integer becomes a long`() {
        assertEquals(12L, plain("12"))
    }

    @Test
    fun `decimal keeps its scale`() {
        assertEquals(BigDecimal("1.50"), plain("1.50"))
    }

    @Test
    fun `json null becomes null`() {
        assertNull(plain("null"))
    }

    @Test
    fun `array becomes a list`() {
        assertEquals(listOf("en", "sw"), plain("[\"en\",\"sw\"]"))
    }

    @Test
    fun `object becomes a map in sorted field order`() {
        val map = plain("{\"b\":1,\"a\":2}") as Map<*, *>
        assertEquals(listOf("a", "b"), map.keys.toList())
        assertEquals(2L, map["a"])
    }

    @Test
    fun `an integer out of range is refused without its digits`() {
        val error =
            assertFailsWith<IllegalArgumentException> {
                plain("123456789012345678901234567890")
            }
        assertFalse(error.message.orEmpty().contains("1234"))
    }

    @Test
    fun `cited value carries the three keys and survives normalisation`() {
        val cited = JsonValues.citedValue(LANGUAGE, "\"en\"", "ADR 0060 W7")
        assertEquals(setOf("value_type", "value", "source_citation"), cited.keys)
        assertEquals(LANGUAGE, cited["value_type"])
        assertEquals("en", cited["value"])
        assertEquals("ADR 0060 W7", cited["source_citation"])
        val normalised = ConfigurationValues.normalise(cited)
        assertEquals(
            mapOf("value_type" to "LANGUAGE", "value" to "en", "source_citation" to "ADR 0060 W7"),
            normalised,
        )
    }

    @Test
    fun `a missing node is null`() {
        val missing = JsonNodeFactory.instance.objectNode().path("absent")
        assertNull(JsonValues.toPlain(missing))
    }

    @Test
    fun `a binary node is refused without its bytes`() {
        val error =
            assertFailsWith<IllegalArgumentException> {
                JsonValues.toPlain(JsonNodeFactory.instance.binaryNode(byteArrayOf(7, 8, 9)))
            }
        assertEquals("Unsupported JSON value.", error.message)
    }

    @Test
    fun `a POJO node is refused without its contents`() {
        val secret = "hidden-value"
        val error =
            assertFailsWith<IllegalArgumentException> {
                JsonValues.toPlain(JsonNodeFactory.instance.pojoNode(secret))
            }
        assertEquals("Unsupported JSON value.", error.message)
        assertFalse(error.message.orEmpty().contains(secret))
    }
}
