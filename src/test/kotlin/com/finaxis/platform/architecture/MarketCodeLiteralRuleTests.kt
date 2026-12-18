package com.finaxis.platform.architecture

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * No code outside `regulatory` names a market or a pack by a string literal (ADR 0060 D6, W3 step
 * 6). The production scan is the rule; the planted fixture proves it bites, and the other tests
 * pin what it must and must not flag. See [MarketCodeLiteralRule] for why this is a source rule.
 */
class MarketCodeLiteralRuleTests {
    @Test
    fun `no production code outside regulatory names a market or pack code`() {
        assertTrue(
            MarketCodeLiteralRule.sourcesUnder(PRODUCTION_ROOTS, REGULATORY).isNotEmpty(),
            "the rule must see the production sources it polices",
        )

        assertEquals(
            emptyList(),
            MarketCodeLiteralRule.violationsUnder(PRODUCTION_ROOTS, REGULATORY),
            "production code outside regulatory names a market or pack code (ADR 0060 D6)",
        )
    }

    @Test
    fun `a planted country check is refused`() {
        val findings = MarketCodeLiteralRule.violationsUnder(listOf(MARKET_FIXTURES), null)

        assertEquals(3, findings.size, "the planted fixture holds three findings: $findings")
        assertTrue(
            findings.any { it.endsWith(" KE-") && it.contains("PlantedMarketChecks.kt") },
            "the country-prefixed pack literal must be found: $findings",
        )
        assertTrue(
            findings.any { it.endsWith(" TZ") && it.contains("PlantedMarketChecks.kt") },
            "the country code must be found: $findings",
        )
        assertTrue(
            findings.any { it.endsWith(" KE-SASRA-DT") && it.contains("PlantedMarketChecks.kt") },
            "the pack code must be found: $findings",
        )
    }

    @Test
    fun `an openapi example is not a finding`() {
        assertEquals(
            emptyList(),
            MarketCodeLiteralRule.violationsIn(
                "Dto.kt",
                "@field:Schema(example = \"KE\")\nval c: String",
            ),
        )
        // The same literal without the example label is a finding, so the exemption is the only
        // reason the example above passes.
        assertEquals(1, MarketCodeLiteralRule.violationsIn("Dto.kt", "val c = \"KE\"").size)
    }

    @Test
    fun `a comment or a currency is not a finding`() {
        assertEquals(
            emptyList(),
            MarketCodeLiteralRule.violationsIn("A.kt", "// \"TZ\"\nval c = \"TZS\""),
        )
    }

    @Test
    fun `the regulatory module itself is not scanned`() {
        val regulatory = File(REGULATORY_ROOT)
        assertTrue(
            MarketCodeLiteralRule.sourcesUnder(listOf(regulatory), null).isNotEmpty(),
            "the regulatory sources must exist for the exemption to mean anything",
        )

        assertEquals(
            emptyList(),
            MarketCodeLiteralRule.violationsUnder(listOf(regulatory), REGULATORY),
            "the exclusion must hide the regulatory module",
        )
        // The exclusion is what hides it: the planted fixture, excluded by its own path, is quiet.
        assertEquals(
            emptyList(),
            MarketCodeLiteralRule.violationsUnder(listOf(MARKET_FIXTURES), "/marketcode/"),
        )
    }

    private companion object {
        const val REGULATORY = "/com/finaxis/platform/regulatory/"
        const val REGULATORY_ROOT = "src/main/kotlin/com/finaxis/platform/regulatory"
        val PRODUCTION_ROOTS = listOf(File("src/main/kotlin"), File("src/main/java"))
        val MARKET_FIXTURES =
            File("src/test/kotlin/com/finaxis/platform/architecture/fixtures/marketcode")
    }
}
