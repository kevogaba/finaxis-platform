package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The contract for a sub-ledger provider's drill-down detail, at its edges (#366, SEC-21).
 *
 * `ControlAccountReconciliationServiceTests` and the integration suite prove a refusal stops a run
 * and writes no row. These pin where the line is: what passes, what does not, and that a refusal
 * names the contract and never the provider's data.
 */
class SubledgerDetailPolicyTests {
    @Test
    fun `references, counts, flags and dates pass unchanged`() {
        val detail =
            mapOf(
                "uuid" to UUID.fromString("0198f1f2-6a3b-7c4d-8e5f-0a1b2c3d4e5f"),
                "date" to LocalDate.of(2026, 1, 31),
                "flag" to false,
                "byte" to 1.toByte(),
                "short" to 2.toShort(),
                "int" to 3,
                "long" to 4L,
                "big" to BigInteger.TEN,
                "decimal" to BigDecimal("12.50"),
                "token" to "SAV-000042",
                "isoDate" to "2026-01-01",
                "path" to "a/b:c.d_e+f-g",
                "absent" to null,
            )

        assertSame(detail, SubledgerDetailPolicy.requireWithinContract(detail))
        assertEquals(emptyMap(), SubledgerDetailPolicy.requireWithinContract(emptyMap()))
    }

    @Test
    fun `the size bounds are inclusive`() {
        val maxEntries = (1..SubledgerDetailPolicy.MAX_ENTRIES).associate { "k$it" to it }
        val longestKey = mapOf("k".repeat(MAX_KEY) to 1)
        val longestToken = mapOf("code" to "X".repeat(SubledgerDetailPolicy.MAX_TOKEN_LENGTH))

        listOf(maxEntries, longestKey, longestToken).forEach {
            SubledgerDetailPolicy.requireWithinContract(it)
        }

        refused(maxEntries + ("extra" to 1))
        refused(mapOf("k".repeat(MAX_KEY + 1) to 1))
        refused(mapOf("code" to "X".repeat(SubledgerDetailPolicy.MAX_TOKEN_LENGTH + 1)))
    }

    @Test
    fun `text, containers and binary floating point are refused`() {
        listOf<Any?>(
            "Wanjiru Kamau",
            "needs review",
            "",
            "tab\there",
            "line\nbreak",
            "trailing newline\n",
            "<script>",
            "naïve",
            mapOf("a" to 1),
            listOf(1, 2),
            intArrayOf(1),
            0.5,
            0.5f,
            Any(),
        ).forEach { value -> refused(mapOf("field" to value)) }
    }

    @Test
    fun `a key must be an identifier`() {
        listOf("", "1abc", "_abc", "has space", "has-dash", "dotted.key", "naïve", "key\n")
            .forEach { refused(mapOf(it to 1)) }
        listOf("a", "A1", "snake_case", "camelCase", "K9_x").forEach {
            SubledgerDetailPolicy.requireWithinContract(mapOf(it to 1))
        }
    }

    @Test
    fun `a refusal names the contract and the key at most, never the data`() {
        val text = "Wanjiru Kamau 0012345678"
        val keyText = "member name Wanjiru"

        val valueRefusal = refused(mapOf("holder" to text))
        val keyRefusal = refused(mapOf(keyText to 1))

        assertEquals(PostingErrorCodes.SUBLEDGER_DETAIL_INVALID, valueRefusal.code)
        assertTrue(text !in valueRefusal.safeDetail, valueRefusal.safeDetail)
        assertTrue("holder" in valueRefusal.safeDetail, "an identifier key may be named")
        assertTrue(keyText !in keyRefusal.safeDetail, "a key that is not an identifier is data")
    }

    private fun refused(detail: Map<String, Any?>): InvalidOperationException =
        assertFailsWith<InvalidOperationException>("$detail") {
            SubledgerDetailPolicy.requireWithinContract(detail)
        }.also { assertEquals(PostingErrorCodes.SUBLEDGER_DETAIL_INVALID, it.code) }

    private companion object {
        const val MAX_KEY = 64
    }
}
