package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.DEFAULT_LANGUAGE
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MARKET_CURRENCY
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.SUPPORTED_LANGUAGES
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ParameterSetRulesTests {
    /** The same version with [key]'s value replaced by [valueJson] (the proposed citation kept). */
    private fun List<ProposedParameter>.replace(
        key: String,
        valueJson: String,
    ) = map { if (it.parameterKey == key) it.copy(valueJson = valueJson) else it }

    private fun days(
        key: String,
        valueJson: String,
    ) = ProposedParameter(key, null, valueJson, "owner decision 26-12-2026")

    private fun codesOf(
        licenceClass: String,
        parameters: List<ProposedParameter>,
    ): List<String> =
        RegulatoryParameterCatalog.checkVersion(licenceClass, parameters).violations.map { it.code }

    @ParameterizedTest
    @ValueSource(strings = ["TIER3A", "TIER3B", "DT", "NWDT"])
    fun `each licence class's minimal valid version passes`(licenceClass: String) {
        val check =
            RegulatoryParameterCatalog.checkVersion(
                licenceClass,
                CatalogueSamples.validVersion(licenceClass),
            )
        assertEquals(emptyList(), check.violations)
        assertEquals(
            check.parameters.map { it.parameterKey }.sorted(),
            check.parameters.map { it.parameterKey },
        )
        assertEquals(CatalogueSamples.validVersion(licenceClass).size, check.parameters.size)
    }

    @Test
    fun `a missing required key is named for the class that requires it`() {
        val withoutLiquidity =
            CatalogueSamples.validVersion("TIER3A").filterNot {
                it.parameterKey == MIN_LIQUIDITY_RATIO_PCT
            }
        val check = RegulatoryParameterCatalog.checkVersion("TIER3A", withoutLiquidity)
        assertEquals(
            listOf(
                ParameterViolation(
                    MIN_LIQUIDITY_RATIO_PCT,
                    RegulatoryParameterErrors.REQUIRED_MISSING,
                    "min_liquidity_ratio_pct is required for licence class TIER3A.",
                ),
            ),
            check.violations,
        )
        assertEquals(emptyList(), check.parameters)
        // DT does not require it (decision F).
        assertEquals(
            emptyList(),
            RegulatoryParameterCatalog
                .checkVersion("DT", CatalogueSamples.validVersion("DT"))
                .violations,
        )
    }

    @Test
    fun `duplicates and cross-key conflicts are refused`() {
        val base = CatalogueSamples.validVersion("NWDT")
        val duplicate = base + base.first { it.parameterKey == DEFAULT_LANGUAGE }
        assertEquals(
            listOf(RegulatoryParameterErrors.KEY_DUPLICATE),
            codesOf("NWDT", duplicate),
        )
        // supported_languages is ["en","sw"] in the sample, so "fr" is not one of them.
        val wrongDefault = base.replace(DEFAULT_LANGUAGE, "\"fr\"")
        assertEquals(listOf(RegulatoryParameterErrors.INCONSISTENT), codesOf("NWDT", wrongDefault))
        val wrongMoney =
            base.replace(MIN_CORE_CAPITAL_AMOUNT, """{"amount":"5000000","currency":"TZS"}""")
        assertEquals(listOf(RegulatoryParameterErrors.INCONSISTENT), codesOf("NWDT", wrongMoney))
    }

    @Test
    fun `money is not escalated before it is late`() {
        fun codes(
            resolve: String,
            escalate: String,
        ) = codesOf(
            "NWDT",
            CatalogueSamples.validVersion("NWDT") +
                days(RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS, resolve) +
                days(RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS, escalate),
        )
        assertEquals(emptyList(), codes("2", "7"))
        assertEquals(emptyList(), codes("10", "10"))
        assertEquals(listOf(RegulatoryParameterErrors.INCONSISTENT), codes("10", "9"))
    }

    @Test
    fun `a default language is judged against the list only when both are valid`() {
        val base = CatalogueSamples.validVersion("NWDT")
        // "xx" is refused on its own; no cross-key violation is added on top of it.
        val invalid = base.replace(DEFAULT_LANGUAGE, "\"xx\"")
        assertEquals(
            listOf(RegulatoryParameterErrors.VALUE_INVALID),
            codesOf("NWDT", invalid),
        )
        val supported = base.replace(SUPPORTED_LANGUAGES, "\"en\"")
        assertEquals(
            listOf(RegulatoryParameterErrors.VALUE_INVALID),
            codesOf("NWDT", supported),
        )
    }

    @Test
    fun `a money currency must equal the market currency`() {
        val base = CatalogueSamples.validVersion("TIER3A")
        // The sample market is TZS; a KES amount is inconsistent with it.
        val kes =
            base.replace(
                MIN_CORE_CAPITAL_AMOUNT,
                """{"amount":"10000000","currency":"KES"}""",
            )
        val check = RegulatoryParameterCatalog.checkVersion("TIER3A", kes)
        assertEquals(
            listOf(MIN_CORE_CAPITAL_AMOUNT to RegulatoryParameterErrors.INCONSISTENT),
            check.violations.map { it.parameterKey to it.code },
        )
        // The same amount in the market currency is accepted.
        assertEquals(
            emptyList(),
            RegulatoryParameterCatalog.checkVersion("TIER3A", base).violations,
        )
    }

    @Test
    fun `a money value with no market currency submitted is inconsistent and required`() {
        val withoutMarket =
            CatalogueSamples.validVersion("TIER3A").filterNot {
                it.parameterKey == MARKET_CURRENCY
            }
        val check = RegulatoryParameterCatalog.checkVersion("TIER3A", withoutMarket)
        assertEquals(
            listOf(
                MARKET_CURRENCY to RegulatoryParameterErrors.REQUIRED_MISSING,
                MIN_CORE_CAPITAL_AMOUNT to RegulatoryParameterErrors.INCONSISTENT,
            ),
            check.violations.map { it.parameterKey to it.code },
        )
    }

    @Test
    fun `an invalid market currency is reported alone, with no currency conflict`() {
        val base = CatalogueSamples.validVersion("TIER3A")
        val invalidMarket = base.replace(MARKET_CURRENCY, "\"tzs\"")
        val check = RegulatoryParameterCatalog.checkVersion("TIER3A", invalidMarket)
        assertEquals(
            listOf(MARKET_CURRENCY to RegulatoryParameterErrors.VALUE_INVALID),
            check.violations.map { it.parameterKey to it.code },
        )
    }

    @Test
    fun `violations are sorted by key then code whatever the input order`() {
        val broken =
            CatalogueSamples
                .validVersion("TIER3B")
                .replace(MIN_LIQUIDITY_RATIO_PCT, "15")
                .replace(DEFAULT_LANGUAGE, "\"xx\"") +
                ProposedParameter("not_a_key", null, "1", "GN 675 of 2019, reg 46(1)") +
                // A key without the key shape yields a violation with a null parameter key.
                ProposedParameter("Not A Key", null, "1", "GN 675 of 2019, reg 46(1)")
        val first = RegulatoryParameterCatalog.checkVersion("TIER3B", broken).violations
        assertTrue(first.size >= 4)
        val nullKeyCount = first.count { it.parameterKey == null }
        assertTrue(nullKeyCount >= 1)
        repeat(5) { seed ->
            val shuffled =
                RegulatoryParameterCatalog
                    .checkVersion("TIER3B", broken.shuffled(Random(seed)))
                    .violations
            assertEquals(first, shuffled)
            // Null-key violations come first, whatever the input order.
            assertTrue(shuffled.take(nullKeyCount).all { it.parameterKey == null })
        }
        assertEquals(first.sortedWith(VIOLATION_ORDER), first)
    }

    @Test
    fun `requireValid throws the first violation and returns the parameters otherwise`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                RegulatoryParameterCatalog.checkVersion("NWDT", emptyList()).requireValid()
            }
        assertEquals(RegulatoryParameterErrors.REQUIRED_MISSING, failure.code)
        val valid = CatalogueSamples.validVersion("NWDT")
        assertEquals(
            valid.size,
            RegulatoryParameterCatalog.checkVersion("NWDT", valid).requireValid().size,
        )
    }

    @Test
    fun `an unknown licence class requires only the keys every class requires`() {
        assertEquals(
            emptyList(),
            RegulatoryParameterCatalog
                .checkVersion("XX", CatalogueSamples.validVersion("TIER3A"))
                .violations,
        )
        val empty = RegulatoryParameterCatalog.checkVersion("XX", emptyList()).violations
        assertEquals(
            listOf(
                DEFAULT_LANGUAGE,
                MARKET_CURRENCY,
                RegulatoryParameterCatalog.MARKET_TIMEZONE,
                SUPPORTED_LANGUAGES,
            ),
            empty.map { it.parameterKey },
        )
        assertTrue(empty.all { it.code == RegulatoryParameterErrors.REQUIRED_MISSING })
    }

    @Test
    fun `an empty set for a class with no required keys is accepted`() {
        val none = RegulatoryParameterCatalog.definitions.map { it.copy(requiredFor = emptySet()) }
        val check =
            ParameterSetRules.check(RegulatoryLicenceClasses.DT, emptyList(), none) {
                error("no parameter is judged")
            }
        assertEquals(emptyList(), check.violations)
        assertEquals(emptyList(), check.parameters)
    }

    private companion object {
        /** The order the set check promises: key (null first), then code, then detail. */
        val VIOLATION_ORDER: Comparator<ParameterViolation> =
            compareBy<ParameterViolation, String?>(nullsFirst<String>()) { it.parameterKey }
                .thenBy { it.code }
                .thenBy { it.detail }
    }
}
