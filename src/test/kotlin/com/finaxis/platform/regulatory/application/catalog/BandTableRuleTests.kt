package com.finaxis.platform.regulatory.application.catalog

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BandTableRuleTests {
    private val key = "provision_table"

    private val kenyan =
        """[{"from_day":0,"to_day":30,"rate_pct":"1"},""" +
            """{"from_day":31,"to_day":90,"rate_pct":"5"},""" +
            """{"from_day":91,"to_day":180,"rate_pct":"25"},""" +
            """{"from_day":181,"to_day":360,"rate_pct":"50.0"},""" +
            """{"from_day":361,"to_day":null,"rate_pct":"100"}]"""

    private fun accepted(json: String): String {
        val node = assertNotNull(CanonicalJson.parseOrNull(json), "fixture: $json")
        return assertIs<ValueCheck.Accepted>(BandTableRule.check(key, node), json).canonicalJson
    }

    /** Refused with the band-table code; [rule] is a phrase the detail must carry. */
    private fun refused(
        json: String,
        rule: String = "",
    ): ValueCheck.Refused {
        val node = assertNotNull(CanonicalJson.parseOrNull(json), "fixture: $json")
        val refusal = assertIs<ValueCheck.Refused>(BandTableRule.check(key, node), json)
        assertEquals(RegulatoryParameterErrors.BAND_TABLE_INVALID, refusal.code, json)
        assertTrue(refusal.detail.startsWith(key), refusal.detail)
        assertTrue(refusal.detail.contains(rule), "${refusal.detail} should name: $rule")
        return refusal
    }

    /** A table of [count] single-day closed bands, the last one open-ended. */
    private fun table(count: Int): String {
        val bands =
            (0 until count).joinToString(",") { day ->
                val end = if (day == count - 1) "null" else "$day"
                """{"from_day":$day,"to_day":$end,"rate_pct":"1"}"""
            }
        return "[$bands]"
    }

    @Test
    fun `a contiguous, non-decreasing table ending open is accepted and canonicalised`() {
        assertEquals(
            """[{"from_day":0,"rate_pct":"1","to_day":30},""" +
                """{"from_day":31,"rate_pct":"5","to_day":90},""" +
                """{"from_day":91,"rate_pct":"25","to_day":180},""" +
                """{"from_day":181,"rate_pct":"50","to_day":360},""" +
                """{"from_day":361,"rate_pct":"100","to_day":null}]""",
            accepted(kenyan),
        )
    }

    @Test
    fun `a canonical table is stable under a second canonicalisation`() {
        val canonical = accepted(kenyan)
        assertEquals(canonical, accepted(canonical))
    }

    @Test
    fun `bands reads an accepted canonical table back in order`() {
        assertEquals(
            listOf(
                ProvisionBand(0, 30, BigDecimal("1")),
                ProvisionBand(31, 90, BigDecimal("5")),
                ProvisionBand(91, 180, BigDecimal("25")),
                ProvisionBand(181, 360, BigDecimal("50")),
                ProvisionBand(361, null, BigDecimal("100")),
            ),
            BandTableRule.bands(accepted(kenyan)),
        )
    }

    @Test
    fun `a single open-ended band and equal neighbouring rates are accepted`() {
        accepted("""[{"from_day":0,"to_day":null,"rate_pct":"0"}]""")
        accepted(
            """[{"from_day":0,"to_day":30,"rate_pct":"5"},""" +
                """{"from_day":31,"to_day":null,"rate_pct":"5"}]""",
        )
    }

    @Test
    fun `a single-day band is accepted when to_day equals from_day`() {
        accepted(
            """[{"from_day":0,"to_day":0,"rate_pct":"1"},""" +
                """{"from_day":1,"to_day":null,"rate_pct":"1"}]""",
        )
    }

    @Test
    fun `the row bound accepts exactly twenty bands and refuses twenty-one`() {
        accepted(table(BandTableRule.MAXIMUM_BANDS))
        refused(table(BandTableRule.MAXIMUM_BANDS + 1), "1 to 20 bands")
    }

    @Test
    fun `an empty table is refused`() {
        refused("[]", "1 to 20 bands")
    }

    @Test
    fun `a table that is not an array is refused`() {
        refused("""{"from_day":0,"to_day":null,"rate_pct":"1"}""", "1 to 20 bands")
        refused("""[1]""", "band 1")
    }

    @Test
    fun `the first band must start at day 0`() {
        refused("""[{"from_day":1,"to_day":null,"rate_pct":"1"}]""", "day 0")
    }

    @Test
    fun `bands must be contiguous with no gap and no overlap`() {
        refused(
            """[{"from_day":0,"to_day":30,"rate_pct":"1"},""" +
                """{"from_day":32,"to_day":null,"rate_pct":"5"}]""",
            "contiguous",
        )
        refused(
            """[{"from_day":0,"to_day":30,"rate_pct":"1"},""" +
                """{"from_day":30,"to_day":null,"rate_pct":"5"}]""",
            "contiguous",
        )
    }

    @Test
    fun `contiguity is judged at the top of the day range`() {
        // A day of Int.MAX_VALUE is the largest accepted day. Int arithmetic would also refuse the
        // successor below, since MAX + 1 wraps negative and no accepted day is negative: this test
        // pins the boundary, not the arithmetic width.
        accepted(
            """[{"from_day":0,"to_day":2147483646,"rate_pct":"1"},""" +
                """{"from_day":2147483647,"to_day":null,"rate_pct":"1"}]""",
        )
        refused(
            """[{"from_day":0,"to_day":2147483647,"rate_pct":"1"},""" +
                """{"from_day":0,"to_day":null,"rate_pct":"1"}]""",
            "contiguous",
        )
    }

    @Test
    fun `a table breaking both contiguity and the open-ended rule names the contiguity break`() {
        // Band 1 is open-ended but not final (the open-ended rule), and the seam between bands 2
        // and 3 leaves a gap (the contiguity rule). Contiguity is judged over every seam first.
        refused(
            """[{"from_day":0,"to_day":null,"rate_pct":"1"},""" +
                """{"from_day":1,"to_day":5,"rate_pct":"1"},""" +
                """{"from_day":7,"to_day":null,"rate_pct":"1"}]""",
            "contiguous",
        )
    }

    @Test
    fun `the final band must be open-ended and no other band may be`() {
        refused("""[{"from_day":0,"to_day":30,"rate_pct":"1"}]""", "must end in an open-ended band")
        refused(
            """[{"from_day":0,"to_day":null,"rate_pct":"1"},""" +
                """{"from_day":1,"to_day":null,"rate_pct":"5"}]""",
            "open-ended",
        )
    }

    @Test
    fun `rates never decrease from one band to the next`() {
        refused(
            """[{"from_day":0,"to_day":30,"rate_pct":"5"},""" +
                """{"from_day":31,"to_day":null,"rate_pct":"1"}]""",
            "never decrease",
        )
    }

    @Test
    fun `a band must hold exactly from_day, to_day and rate_pct`() {
        refused("""[{"from_day":0,"rate_pct":"1"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"1","note":"x"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null}]""", "band 1")
    }

    @Test
    fun `a malformed second band is named as band 2, not band 1`() {
        val refusal =
            refused(
                """[{"from_day":0,"to_day":30,"rate_pct":"1"},""" +
                    """{"from_day":31,"to_day":null}]""",
                "band 2",
            )
        assertFalse(refusal.detail.contains("band 1"), refusal.detail)
    }

    @Test
    fun `a band day must be a whole JSON number from zero to the largest int`() {
        accepted(
            """[{"from_day":0,"to_day":2147483646,"rate_pct":"1"},""" +
                """{"from_day":2147483647,"to_day":null,"rate_pct":"1"}]""",
        )
        refused("""[{"from_day":-1,"to_day":null,"rate_pct":"1"}]""", "band 1")
        refused("""[{"from_day":"0","to_day":null,"rate_pct":"1"}]""", "band 1")
        refused("""[{"from_day":1.0,"to_day":null,"rate_pct":"1"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":2147483648,"rate_pct":"1"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":2147483647.5,"rate_pct":"1"}]""", "band 1")
    }

    @Test
    fun `a to_day before from_day is refused`() {
        refused("""[{"from_day":5,"to_day":4,"rate_pct":"1"}]""", "band 1")
    }

    @Test
    fun `a rate is a PERCENT decimal string between zero and one hundred`() {
        accepted("""[{"from_day":0,"to_day":null,"rate_pct":"-0"}]""")
        assertEquals(
            listOf(ProvisionBand(0, null, BigDecimal.ZERO)),
            BandTableRule.bands(accepted("""[{"from_day":0,"to_day":null,"rate_pct":"-0"}]""")),
        )
        accepted("""[{"from_day":0,"to_day":null,"rate_pct":"100"}]""")
        accepted("""[{"from_day":0,"to_day":null,"rate_pct":"0.0001"}]""")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"100.0001"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"0.00001"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"101"}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"-1"}]""", "band 1")
    }

    @Test
    fun `a rate holds exactly twenty integer digits, never more`() {
        accepted("""[{"from_day":0,"to_day":null,"rate_pct":"${"0".repeat(19)}1"}]""")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":"${"0".repeat(20)}1"}]""", "band 1")
    }

    @Test
    fun `a rate is a decimal string, never a JSON number`() {
        refused("""[{"from_day":0,"to_day":null,"rate_pct":5}]""", "band 1")
        refused("""[{"from_day":0,"to_day":null,"rate_pct":5.0}]""", "band 1")
    }

    @Test
    fun `bands refuses text that is not a canonical band table`() {
        assertFailsWith<IllegalArgumentException> { BandTableRule.bands("{}") }
        assertFailsWith<IllegalArgumentException> { BandTableRule.bands("{\"a\":1}") }
        assertFailsWith<IllegalArgumentException> { BandTableRule.bands("[]") }
        assertFailsWith<IllegalArgumentException> { BandTableRule.bands("not json") }
        // Parses and is valid, but is not the canonical text: unsorted fields, spaces, "1.0".
        assertFailsWith<IllegalArgumentException> {
            BandTableRule.bands("""[{"to_day":null,"from_day":0,"rate_pct":"1"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            BandTableRule.bands("""[{"from_day": 0,"to_day":null,"rate_pct":"1"}]""")
        }
        assertFailsWith<IllegalArgumentException> {
            BandTableRule.bands("""[{"from_day":0,"to_day":null,"rate_pct":"1.0"}]""")
        }
    }

    @Test
    fun `bands refuses a day beyond the largest int instead of truncating it`() {
        // 4294967296 truncates to 0 under intValue(), which would read as a valid first band.
        val thrown =
            assertFailsWith<IllegalArgumentException> {
                BandTableRule.bands("""[{"from_day":4294967296,"to_day":null,"rate_pct":"1"}]""")
            }
        assertFalse(thrown.message.orEmpty().contains("4294967296"), thrown.message)
    }

    @Test
    fun `a refusal names the key and the rule, never the submitted value`() {
        val refusal = refused("""[{"from_day":0,"to_day":null,"rate_pct":"101.5"}]""")
        assertFalse(refusal.detail.contains("101.5"), refusal.detail)
    }
}
