package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind.ADDED
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind.CHANGED
import com.finaxis.platform.regulatory.application.catalog.ParameterChangeKind.REMOVED
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE_LIST
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.PERCENT
import java.time.OffsetDateTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegulatoryParameterDiffTests {
    private fun p(
        key: String,
        json: String,
        citation: String = "GN 675 of 2019",
        type: RegulatoryParameterValueType = PERCENT,
    ) = ValidatedParameter(
        parameterKey = key,
        valueType = type,
        canonicalValueJson = json,
        sourceCitation = citation,
    )

    private fun storedRow(
        key: String,
        type: RegulatoryParameterValueType,
        valueJson: String,
        citation: String = "GN 675 of 2019",
    ) = RegulatoryParameter(
        id = uuidV7(),
        packVersionId = uuidV7(),
        parameterRevision = 1,
        parameterKey = key,
        valueType = type,
        valueJson = valueJson,
        sourceCitation = citation,
        createdAt = OffsetDateTime.parse("2026-12-18T00:00:00+03:00"),
        createdBy = null,
    )

    private fun validated(version: String): List<ValidatedParameter> =
        CatalogueSamples
            .validVersion(version)
            .map { RegulatoryParameterCatalog.check(it).parameter!! }

    @Test
    fun `added, removed and changed keys come out sorted by key`() {
        val before = listOf(p("b_key", "\"15\""), p("c_key", "\"8\""), p("d_key", "\"6\""))
        val after = listOf(p("d_key", "\"6\""), p("a_key", "\"1\""), p("c_key", "\"10\""))
        assertEquals(
            listOf("a_key" to ADDED, "b_key" to REMOVED, "c_key" to CHANGED),
            RegulatoryParameterDiff.between(before, after).map { it.parameterKey to it.kind },
        )
        val changed = RegulatoryParameterDiff.between(before, after).last()
        assertEquals("\"8\"", changed.before!!.canonicalValueJson)
        assertEquals("\"10\"", changed.after!!.canonicalValueJson)
    }

    @Test
    fun `an added key has no before side and a removed key has no after side`() {
        val added =
            RegulatoryParameterDiff.between(emptyList(), listOf(p("a_key", "\"1\""))).single()
        assertNull(added.before)
        assertEquals("\"1\"", added.after!!.canonicalValueJson)
        val removed =
            RegulatoryParameterDiff.between(listOf(p("a_key", "\"1\"")), emptyList()).single()
        assertEquals("\"1\"", removed.before!!.canonicalValueJson)
        assertNull(removed.after)
    }

    @Test
    fun `a citation-only change is a change and identical versions have no difference`() {
        assertEquals(
            listOf(CHANGED),
            RegulatoryParameterDiff
                .between(
                    listOf(p("k", "\"8\"", citation = "LN 82 reg 11")),
                    listOf(p("k", "\"8\"", citation = "LN 82 reg 11(1)(b)")),
                ).map { it.kind },
        )
        val version = validated("TIER3A")
        assertEquals(emptyList(), RegulatoryParameterDiff.between(version, version.reversed()))
    }

    @Test
    fun `a type-only change is a change`() {
        val difference =
            RegulatoryParameterDiff
                .between(
                    listOf(p("k", "\"8\"", type = PERCENT)),
                    listOf(p("k", "\"8\"", type = RegulatoryParameterValueType.DECIMAL)),
                ).single()
        assertEquals(CHANGED, difference.kind)
        assertEquals(PERCENT, difference.before!!.valueType)
        assertEquals(RegulatoryParameterValueType.DECIMAL, difference.after!!.valueType)
    }

    @Test
    fun `values equal in canonical form are unchanged`() {
        val before =
            RegulatoryParameterCatalog
                .check(
                    ProposedParameter(
                        parameterKey = "min_liquidity_ratio_pct",
                        valueType = null,
                        valueJson = "\"15.50\"",
                        sourceCitation = "GN 675 of 2019, reg 46(1)",
                    ),
                ).parameter!!
        val after =
            RegulatoryParameterCatalog
                .check(
                    ProposedParameter(
                        parameterKey = "min_liquidity_ratio_pct",
                        valueType = null,
                        valueJson = "\"15.5\"",
                        sourceCitation = "GN 675 of 2019, reg 46(1)",
                    ),
                ).parameter!!
        assertEquals(emptyList(), RegulatoryParameterDiff.between(listOf(before), listOf(after)))
    }

    @Test
    fun `empty against empty has no difference`() {
        assertEquals(emptyList(), RegulatoryParameterDiff.between(emptyList(), emptyList()))
    }

    @Test
    fun `empty against full adds every key and full against empty removes every key`() {
        val full = validated("NWDT")
        val added = RegulatoryParameterDiff.between(emptyList(), full)
        assertEquals(full.map { it.parameterKey }.sorted(), added.map { it.parameterKey })
        assertTrue(added.all { it.kind == ADDED && it.before == null })
        val removed = RegulatoryParameterDiff.between(full, emptyList())
        assertEquals(full.map { it.parameterKey }.sorted(), removed.map { it.parameterKey })
        assertTrue(removed.all { it.kind == REMOVED && it.after == null })
    }

    @Test
    fun `the diff is the same for any input order`() {
        val before = validated("TIER3A")
        val after = validated("NWDT")
        val expected = RegulatoryParameterDiff.between(before, after)
        assertTrue(expected.map { it.kind }.toSet().size > 1)
        repeat(5) { seed ->
            assertEquals(
                expected,
                RegulatoryParameterDiff.between(
                    before.shuffled(Random(seed)),
                    after.shuffled(Random(seed + 7)),
                ),
            )
        }
    }

    @Test
    fun `stored rows are compared on their canonical value`() {
        // jsonb re-spaces its text, so the stored form has spaces the canonical form lacks.
        val spaced = storedRow("supported_languages", LANGUAGE_LIST, "[\"en\", \"sw\"]")
        val compact = storedRow("supported_languages", LANGUAGE_LIST, """["en","sw"]""")
        assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(listOf(spaced), listOf(compact)))
        val added = RegulatoryParameterDiff.ofStored(emptyList(), listOf(spaced)).single()
        assertEquals("""["en","sw"]""", added.after!!.canonicalValueJson)
    }

    @Test
    fun `stored rows with a changed value are reported as a value change only`() {
        val before = storedRow("supported_languages", LANGUAGE_LIST, """["en"]""")
        val after = storedRow("supported_languages", LANGUAGE_LIST, """["en","sw"]""")
        val difference = RegulatoryParameterDiff.ofStored(listOf(before), listOf(after)).single()
        assertEquals(CHANGED, difference.kind)
        val (old, new) = difference.before!! to difference.after!!
        assertEquals("""["en"]""", old.canonicalValueJson)
        assertEquals("""["en","sw"]""", new.canonicalValueJson)
        assertEquals(old.sourceCitation, new.sourceCitation)
    }

    @Test
    fun `stored rows with a changed citation only are reported as a citation change only`() {
        val before = storedRow("supported_languages", LANGUAGE_LIST, """["en"]""")
        val after = storedRow("supported_languages", LANGUAGE_LIST, """["en"]""", "LN 82 of 2020")
        val difference = RegulatoryParameterDiff.ofStored(listOf(before), listOf(after)).single()
        assertEquals(CHANGED, difference.kind)
        val (old, new) = difference.before!! to difference.after!!
        assertEquals("GN 675 of 2019", old.sourceCitation)
        assertEquals("LN 82 of 2020", new.sourceCitation)
        assertEquals(old.canonicalValueJson, new.canonicalValueJson)
    }

    @Test
    fun `stored money rows that differ only in field order or spacing are unchanged`() {
        val money = RegulatoryParameterValueType.MONEY
        val stored =
            storedRow("minimum_capital", money, """{"currency": "TZS", "amount": "1"}""")
        val reordered =
            storedRow("minimum_capital", money, """{"amount":"1","currency":"TZS"}""")
        assertEquals(
            emptyList(),
            RegulatoryParameterDiff.ofStored(listOf(stored), listOf(reordered)),
        )
    }

    @Test
    fun `a stored row that jsonb respaced past the input cap is still compared`() {
        val items = List(800) { "\"ab\"" }
        val compact = items.joinToString(",", "[", "]")
        val spaced = items.joinToString(", ", "[", "]")
        val before = storedRow("supported_languages", LANGUAGE_LIST, compact)
        val after = storedRow("supported_languages", LANGUAGE_LIST, spaced)
        assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(listOf(before), listOf(after)))
    }

    @Test
    fun `a key given twice on one side is refused`() {
        assertFailsWith<IllegalArgumentException> {
            RegulatoryParameterDiff.between(listOf(p("k", "\"1\""), p("k", "\"2\"")), emptyList())
        }
    }

    @Test
    fun `a duplicate refusal names no key value`() {
        val error =
            assertFailsWith<IllegalArgumentException> {
                RegulatoryParameterDiff.between(
                    emptyList(),
                    listOf(p("zz_secret_key", "\"1\""), p("zz_secret_key", "\"2\"")),
                )
            }
        assertFalse(error.message.orEmpty().contains("zz_secret_key"))
        assertFalse(error.message.orEmpty().contains("\"2\""))
    }
}
