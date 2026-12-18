package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.regulatory.application.catalog.CanonicalJson
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.CURRENCY
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.DECIMAL
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE_LIST
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.MONEY
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.TIMEZONE
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class PackVersionDigestTests {
    private val packCode = "XA-R509-DIGEST"
    private val effectiveFrom: LocalDate = LocalDate.of(2041, 1, 1)

    private val documentA =
        listOf(
            ValidatedParameter("default_language", LANGUAGE, "\"en\"", "ADR 0060 W7"),
            ValidatedParameter("market_currency", CURRENCY, "\"TZS\"", "ISO 4217"),
            ValidatedParameter(
                "market_timezone",
                TIMEZONE,
                "\"Africa/Dar_es_Salaam\"",
                "IANA time zone database",
            ),
            ValidatedParameter(
                "supported_languages",
                LANGUAGE_LIST,
                "[\"en\",\"sw\"]",
                "ADR 0060 W7",
            ),
        )

    private val money =
        listOf(
            ValidatedParameter(
                "min_core_capital_amount",
                MONEY,
                "{\"amount\":\"10000000\",\"currency\":\"TZS\"}",
                "GN 675 of 2019, reg 18(1)",
            ),
        )

    @Test
    fun `digest matches the vector for document A`() {
        assertEquals(
            "7ba8765751b596d1c4e9f631934dac6f6d3c2f84b6aeaea1879600bc88fed76d",
            PackVersionDigest.of(packCode, 1, effectiveFrom, documentA),
        )
    }

    @Test
    fun `digest matches the vector for version 2`() {
        assertEquals(
            "28f8cb8656e0add0f0078ed21c2907d00419261186a8768fd57c350e0db7d880",
            PackVersionDigest.of(packCode, 2, effectiveFrom, documentA),
        )
    }

    @Test
    fun `digest matches the vector for a changed citation`() {
        val changed =
            documentA.map {
                if (it.parameterKey ==
                    "market_currency"
                ) {
                    it.copy(sourceCitation = "ISO 4217:2015")
                } else {
                    it
                }
            }
        assertEquals(
            "b561985d81eeb7356d2cf29bddb5c7682b90583bf1d6dd51bc4006d1d7e304eb",
            PackVersionDigest.of(packCode, 1, effectiveFrom, changed),
        )
    }

    @Test
    fun `digest matches the vector for an empty list`() {
        assertEquals(
            "248530934017bc73b9aa01e44412fb94b7fa7730e5486edb89eaad7fc930789f",
            PackVersionDigest.of(packCode, 1, effectiveFrom, emptyList()),
        )
    }

    @Test
    fun `digest matches the vector for a money value`() {
        assertEquals(
            "c1050744ae08b77236269f12e12a3e110eaa5b393ef631ada0898709b95bf1a5",
            PackVersionDigest.of(packCode, 1, effectiveFrom, money),
        )
    }

    @Test
    fun `digest ignores parameter order`() {
        assertEquals(
            "7ba8765751b596d1c4e9f631934dac6f6d3c2f84b6aeaea1879600bc88fed76d",
            PackVersionDigest.of(packCode, 1, effectiveFrom, documentA.reversed()),
        )
    }

    @Test
    fun `digest of a money value whose fields arrive reordered is unchanged`() {
        val reordered =
            listOf(
                ValidatedParameter(
                    "min_core_capital_amount",
                    MONEY,
                    CanonicalJson.canonicalize("{\"currency\":\"TZS\",\"amount\":\"10000000\"}"),
                    "GN 675 of 2019, reg 18(1)",
                ),
            )
        assertEquals(
            "c1050744ae08b77236269f12e12a3e110eaa5b393ef631ada0898709b95bf1a5",
            PackVersionDigest.of(packCode, 1, effectiveFrom, reordered),
        )
    }

    @Test
    fun `digest changes when the content changes`() {
        assertNotEquals(
            PackVersionDigest.of(packCode, 1, effectiveFrom, documentA),
            PackVersionDigest.of(packCode, 1, effectiveFrom.plusDays(1), documentA),
        )
    }

    /**
     * The digested text is raw UTF-8, so this digest is the offline one of
     * `json.dumps(..., ensure_ascii=False)`, not the escaped form (#511's seeds depend on it).
     */
    @Test
    fun `digest matches the vector for a non-ASCII citation`() {
        assertEquals(
            "cfaaf294c27ee084a9e7d7e2045a373f3bd0a04a4b9f9ef37583697ffbc8664f",
            PackVersionDigest.of(packCode, 1, effectiveFrom, single("Sheria ya Benki — kif. 18")),
        )
    }

    /**
     * The text is `a"b\c<TAB>d<U+0001>e<U+001F>z` escaped as the canonical form does: `\"`, `\\`,
     * `\t`, `\u0001` and `\u001F` (UPPERCASE hex). The expected digest was computed by hashing the
     * hand-written text, not by Python's escaping, which writes lowercase.
     */
    @Test
    fun `digest matches the vector for quotes, backslashes and control characters`() {
        assertEquals(
            "f024366c3735503b74ad932e23fa1b4be4c9fb279b0e68b7dfdbd0bd51b76aa4",
            PackVersionDigest.of(
                packCode,
                1,
                effectiveFrom,
                single("a\"b\\c\td\u0001e\u001Fz"),
            ),
        )
    }

    /** A decimal keeps its scale in the canonical text, so the two spellings digest apart. */
    @Test
    fun `a decimal keeps its scale so 1 point 50 and 1 point 5 digest differently`() {
        assertEquals("1.50", CanonicalJson.canonicalize("1.50"))
        assertEquals("1.5", CanonicalJson.canonicalize("1.5"))
        assertNotEquals(
            PackVersionDigest.of(packCode, 1, effectiveFrom, decimal("1.50")),
            PackVersionDigest.of(packCode, 1, effectiveFrom, decimal("1.5")),
        )
    }

    private fun single(citation: String): List<ValidatedParameter> =
        listOf(ValidatedParameter("default_language", LANGUAGE, "\"sw\"", citation))

    private fun decimal(json: String): List<ValidatedParameter> =
        listOf(ValidatedParameter("minimum_ratio", DECIMAL, json, "ADR 0060 W7"))
}
