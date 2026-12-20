package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.DEFAULT_LANGUAGE
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.SUPPORTED_LANGUAGES
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.DECIMAL
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.PERCENT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegulatoryParameterCatalogKeyTests {
    private fun codes(parameter: ProposedParameter): List<String> =
        RegulatoryParameterCatalog.check(parameter).violations.map { it.code }

    private fun proposal(
        key: String,
        json: String,
        citation: String = "GN 675 of 2019, reg 46(1)",
    ) = ProposedParameter(key, null, json, citation)

    @Test
    fun `every catalogue key has samples and every sample names a catalogue key`() {
        assertEquals(
            RegulatoryParameterCatalog.keys(),
            CatalogueSamples.samples.map { it.key }.toSet(),
        )
        assertEquals(RegulatoryParameterCatalog.keys().size, CatalogueSamples.samples.size)
        CatalogueSamples.samples.forEach { sample ->
            assertTrue(sample.accepted.isNotEmpty() && sample.refused.isNotEmpty(), sample.key)
        }
    }

    @Test
    fun `every key accepts its valid values in canonical form`() {
        CatalogueSamples.samples.forEach { sample ->
            sample.accepted.forEach { json ->
                val check =
                    RegulatoryParameterCatalog.check(proposal(sample.key, json, sample.citation))
                assertEquals(emptyList(), check.violations, "${sample.key} accepts $json")
                val parameter = assertNotNull(check.parameter, "${sample.key} accepts $json")
                assertEquals(
                    RegulatoryParameterCatalog.definition(sample.key)!!.valueType,
                    parameter.valueType,
                )
                assertEquals(
                    CanonicalJson.canonicalize(parameter.canonicalValueJson),
                    parameter.canonicalValueJson,
                    "${sample.key} is stored canonically",
                )
                assertEquals(sample.citation, parameter.sourceCitation)
            }
        }
    }

    @Test
    fun `every key refuses its malformed values as a value error on that key`() {
        CatalogueSamples.samples.forEach { sample ->
            sample.refused.forEach { json ->
                val check =
                    RegulatoryParameterCatalog.check(proposal(sample.key, json, sample.citation))
                assertNull(check.parameter, "${sample.key} refuses $json")
                assertEquals(
                    listOf(RegulatoryParameterErrors.VALUE_INVALID),
                    check.violations.map { it.code },
                    "${sample.key} refuses $json",
                )
                assertEquals(sample.key, check.violations.single().parameterKey)
            }
        }
    }

    @Test
    fun `a percent key accepts its exact boundaries and refuses one step past each`() {
        val key = MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT
        val citation = "GN 675 of 2019, reg 18(3)(a)"
        listOf("\"0\"", "\"100\"", "\"0.0001\"", "\"99.9999\"").forEach { json ->
            val violations =
                RegulatoryParameterCatalog.check(proposal(key, json, citation)).violations
            assertEquals(emptyList(), violations, json)
        }
        listOf("\"-0.0001\"", "\"100.0001\"", "\"100.00001\"", "\"0.00001\"").forEach { json ->
            assertEquals(
                listOf(RegulatoryParameterErrors.VALUE_INVALID),
                codes(proposal(key, json, citation)),
                json,
            )
        }
    }

    @Test
    fun `a language list accepts one and ten members and refuses zero and eleven`() {
        val citation = "ADR 0060 W7"
        assertEquals(emptyList(), codes(proposal(SUPPORTED_LANGUAGES, """["en"]""", citation)))
        val ten = (1..10).joinToString(",", "[", "]") { "\"${LANGUAGES[it - 1]}\"" }
        assertEquals(emptyList(), codes(proposal(SUPPORTED_LANGUAGES, ten, citation)))
        val eleven = (1..11).joinToString(",", "[", "]") { "\"${LANGUAGES[it - 1]}\"" }
        assertEquals(
            listOf(RegulatoryParameterErrors.VALUE_INVALID),
            codes(proposal(SUPPORTED_LANGUAGES, eleven, citation)),
        )
        assertEquals(
            listOf(RegulatoryParameterErrors.VALUE_INVALID),
            codes(proposal(SUPPORTED_LANGUAGES, "[]", citation)),
        )
    }

    @Test
    fun `an unknown key is named without echoing the submitted key`() {
        val check =
            RegulatoryParameterCatalog.check(
                proposal("SECRET_KEY_NOT_IN_CATALOGUE", "\"15\"", "GN 675 of 2019, reg 46(1)"),
            )
        assertEquals(
            listOf(RegulatoryParameterErrors.KEY_UNKNOWN),
            check.violations.map { it.code },
        )
        assertNull(check.violations.single().parameterKey)
        assertFalse(
            check.violations
                .single()
                .detail
                .contains("SECRET_KEY"),
        )
        assertEquals("Unknown regulatory parameter key.", check.violations.single().detail)
    }

    @Test
    fun `an unknown key of the key shape is named by that key, and its detail is still fixed`() {
        val check =
            RegulatoryParameterCatalog.check(proposal("min_liquidity_pct", "\"15\"", "GN 675"))
        assertEquals("min_liquidity_pct", check.violations.single().parameterKey)
        assertEquals("Unknown regulatory parameter key.", check.violations.single().detail)
    }

    @Test
    fun `an unknown key stops the check before the citation and value are judged`() {
        assertEquals(
            listOf(RegulatoryParameterErrors.KEY_UNKNOWN),
            codes(ProposedParameter("min_liquidity_pct", null, "15", "")),
        )
    }

    @Test
    fun `a declared type that differs from the catalogue's is refused, naming the catalogue's`() {
        val check =
            RegulatoryParameterCatalog.check(
                ProposedParameter(
                    MIN_LIQUIDITY_RATIO_PCT,
                    DECIMAL,
                    "\"15\"",
                    "GN 675 of 2019, reg 46(1)",
                ),
            )
        assertEquals(
            listOf(RegulatoryParameterErrors.VALUE_TYPE_MISMATCH),
            check.violations.map { it.code },
        )
        assertEquals(
            "The catalogue's type for parameter $MIN_LIQUIDITY_RATIO_PCT is PERCENT.",
            check.violations.single().detail,
        )
    }

    @Test
    fun `a declared type that matches the catalogue's is accepted`() {
        val check =
            RegulatoryParameterCatalog.check(
                ProposedParameter(
                    MIN_LIQUIDITY_RATIO_PCT,
                    PERCENT,
                    "\"15\"",
                    "GN 675 of 2019, reg 46(1)",
                ),
            )
        assertEquals(emptyList(), check.violations)
    }

    @Test
    fun `a missing citation and a wrong value kind are both reported, citation first`() {
        assertEquals(
            listOf(
                RegulatoryParameterErrors.CITATION_MISSING,
                RegulatoryParameterErrors.VALUE_INVALID,
            ),
            codes(ProposedParameter(MIN_LIQUIDITY_RATIO_PCT, null, "15", "")),
        )
    }

    @Test
    fun `a blank citation alone is named and a valid value passes`() {
        assertEquals(
            listOf(RegulatoryParameterErrors.CITATION_MISSING),
            codes(proposal(MIN_LIQUIDITY_RATIO_PCT, "\"15\"", " ")),
        )
    }

    @Test
    fun `a value is never echoed into a violation`() {
        val check =
            RegulatoryParameterCatalog.check(
                proposal(MIN_LIQUIDITY_RATIO_PCT, "\"SECRETVALUE\"", "GN 675 of 2019, reg 46(1)"),
            )
        assertFalse(check.violations.any { it.detail.contains("SECRETVALUE") })
    }

    @Test
    fun `a prudential key refuses a decision citation`() {
        assertEquals(
            listOf(RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED),
            codes(proposal(MIN_LIQUIDITY_RATIO_PCT, "\"15\"", "owner decision 17-12-2026")),
        )
    }

    @Test
    fun `a language key refuses an instrument citation`() {
        assertEquals(
            listOf(RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED),
            codes(proposal(DEFAULT_LANGUAGE, "\"en\"", "GN 675 of 2019, reg 77(3)")),
        )
    }

    @Test
    fun `the citation of a value that is also refused reports both, in rule order`() {
        assertEquals(
            listOf(
                RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                RegulatoryParameterErrors.VALUE_INVALID,
            ),
            codes(proposal(MIN_LIQUIDITY_RATIO_PCT, "\"abc\"", "owner decision 17-12-2026")),
        )
    }

    private companion object {
        val LANGUAGES = listOf("en", "sw", "fr", "de", "es", "it", "pt", "nl", "ar", "zh", "ja")
    }
}
