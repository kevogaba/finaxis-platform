package com.finaxis.platform.regulatory.application.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanonicalJsonTests {
    @Test
    fun `object fields are sorted and whitespace removed at every depth`() {
        assertEquals(
            """{"a":{"x":1,"y":[2,{"m":true,"n":null}]},"b":"s"}""",
            CanonicalJson.canonicalize(
                """{ "b": "s", "a": {"y": [2, {"n": null, "m": true}], "x": 1} }""",
            ),
        )
    }

    @Test
    fun `decimal text is kept exactly as written`() {
        assertEquals("""[0.1,1.50]""", CanonicalJson.canonicalize("[0.1, 1.50]"))
    }

    @Test
    fun `exponent notation is written as plain decimal text`() {
        assertEquals("[100,0.15]", CanonicalJson.canonicalize("[1e2, 1.5E-1]"))
    }

    @Test
    fun `equal numeric values with different scale stay distinct`() {
        assertEquals("[1.5,1.50]", CanonicalJson.canonicalize("[1.5, 1.50]"))
        assertEquals("[1.0,1]", CanonicalJson.canonicalize("[1.0, 1]"))
    }

    @Test
    fun `canonicalisation is idempotent`() {
        listOf(
            """{ "b": 1.50, "a": [1e2, {"y": "s", "x": null}] }""",
            """[1.5E-1, true, "text"]""",
            """{"k":{"z":[1.0],"a":false}}""",
        ).forEach { input ->
            val once = CanonicalJson.canonicalize(input)
            assertEquals(once, CanonicalJson.canonicalize(once), input)
        }
    }

    @Test
    fun `a value of exactly the maximum length is accepted`() {
        val text = "\"" + "a".repeat(CanonicalJson.MAXIMUM_LENGTH - 2) + "\""
        assertEquals(CanonicalJson.MAXIMUM_LENGTH, text.length)
        assertNotNull(CanonicalJson.parseOrNull(text))
    }

    @Test
    fun `nesting too deep is refused`() {
        assertNull(CanonicalJson.parseOrNull("[".repeat(4096)))
    }

    @Test
    fun `blank, malformed, duplicate, trailing and oversized text is refused`() {
        listOf(
            "",
            "  ",
            "{",
            """{"a":1,"a":2}""",
            "1 2",
            "[1] x",
            "\"" + "a".repeat(4095) + "\"",
        ).forEach { assertNull(CanonicalJson.parseOrNull(it), it.take(20)) }
    }

    @Test
    fun `a number beyond the writer's scale limit is refused as not canonical`() {
        assertNull(CanonicalJson.parseOrNull("1e999999999"))
        assertNull(CanonicalJson.parseOrNull("""{"a":[1e999999999]}"""))
        val failure =
            assertFailsWith<IllegalArgumentException> {
                CanonicalJson.canonicalize("1e999999999")
            }
        assertFalse(failure.message.orEmpty().contains("999999999"))
    }

    @Test
    fun `an overflowing exponent is refused as not canonical without echoing its digits`() {
        listOf("1e9999999999", "1.5e99999999999999", "[1e-2147483649]").forEach { input ->
            assertNull(CanonicalJson.parseOrNull(input), input)
            val failures =
                listOf(
                    assertFailsWith<IllegalArgumentException> { CanonicalJson.canonicalize(input) },
                    assertFailsWith<IllegalArgumentException> {
                        CanonicalJson.canonicalizeStored(input)
                    },
                )
            failures.forEach { assertFalse(it.message.orEmpty().any(Char::isDigit), input) }
        }
    }

    @Test
    fun `a stored value that only jsonb spacing lengthens past the cap canonicalises`() {
        // 800 two-character strings: 4001 code points compact, 4800 once jsonb adds a space
        // after each comma.
        val items = List(800) { "\"ab\"" }
        val compact = items.joinToString(",", "[", "]")
        val spaced = items.joinToString(", ", "[", "]")
        assertTrue(compact.length <= CanonicalJson.MAXIMUM_LENGTH)
        assertTrue(spaced.length > CanonicalJson.MAXIMUM_LENGTH)
        assertEquals(compact, CanonicalJson.canonicalizeStored(spaced))
        assertNull(CanonicalJson.parseOrNull(spaced))
        assertFailsWith<IllegalArgumentException> { CanonicalJson.canonicalize(spaced) }
    }

    @Test
    fun `a stored value that is not valid JSON is refused without echoing it`() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                CanonicalJson.canonicalizeStored("{x")
            }
        assertFalse(failure.message.orEmpty().contains("{x"))
        assertFailsWith<IllegalArgumentException> { CanonicalJson.canonicalizeStored("  ") }
    }

    @Test
    fun `a refused canonicalisation names no part of the submitted text`() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                CanonicalJson.canonicalize("{x")
            }
        assertFalse(failure.message.orEmpty().contains("{x"))
    }
}
