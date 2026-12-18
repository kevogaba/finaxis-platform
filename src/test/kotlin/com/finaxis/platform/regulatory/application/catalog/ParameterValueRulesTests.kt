package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.BOOLEAN
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.CURRENCY
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.DECIMAL
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.ENUM
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.INTEGER
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.LANGUAGE_LIST
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.MONEY
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.MONTH_DAY
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.PERCENT
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType.TIMEZONE
import java.math.BigDecimal
import java.time.DayOfWeek
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParameterValueRulesTests {
    /** A definition of [type]; list and item bounds are set with `copy`, as the rules read them. */
    private fun def(
        type: RegulatoryParameterValueType,
        minimum: BigDecimal? = null,
        maximum: BigDecimal? = null,
        allowedValues: List<String> = emptyList(),
    ) = RegulatoryParameterDefinition(
        key = "sample_key",
        valueType = type,
        unit = "unit",
        owningEpic = "E0",
        description = "A sample parameter.",
        citationForms = setOf(CitationForm.INSTRUMENT),
        minimum = minimum,
        maximum = maximum,
        allowedValues = allowedValues,
    )

    private fun accepts(
        definition: RegulatoryParameterDefinition,
        json: String,
    ): String {
        val node = assertNotNull(CanonicalJson.parseOrNull(json), "fixture: $json")
        val accepted =
            assertIs<ValueCheck.Accepted>(ParameterValueRules.check(definition, node), json)
        return accepted.canonicalJson
    }

    private fun refuses(
        definition: RegulatoryParameterDefinition,
        json: String,
    ) {
        val node = assertNotNull(CanonicalJson.parseOrNull(json), "fixture: $json")
        val refused =
            assertIs<ValueCheck.Refused>(ParameterValueRules.check(definition, node), json)
        assertEquals(RegulatoryParameterErrors.VALUE_INVALID, refused.code, json)
        assertTrue(refused.detail.startsWith("sample_key must be "), refused.detail)
    }

    @Test
    fun `boolean is a JSON boolean only`() {
        val boolean = def(BOOLEAN)
        assertEquals("true", accepts(boolean, "true"))
        assertEquals("false", accepts(boolean, "false"))
        listOf("\"true\"", "1", "0", "null", "[]").forEach { refuses(boolean, it) }
    }

    @Test
    fun `integer is an integral JSON number within its bounds`() {
        val integer = def(INTEGER, minimum = BigDecimal.ONE, maximum = BigDecimal.TEN)
        assertEquals("1", accepts(integer, "1"))
        assertEquals("10", accepts(integer, "10"))
        listOf("0", "11", "1.5", "\"1\"", "true", "null").forEach { refuses(integer, it) }
    }

    @Test
    fun `integer refuses a decimal node even when it has no fraction`() {
        val integer = def(INTEGER)
        assertEquals("100", accepts(integer, "100"))
        assertEquals("0", accepts(integer, "-0"))
        listOf("1.0", "1e2", "2.50", "1E2").forEach { refuses(integer, it) }
    }

    @Test
    fun `decimal is a decimal string, canonicalised with trailing zeros removed`() {
        val decimal = def(DECIMAL)
        assertEquals("\"8\"", accepts(decimal, "\"8\""))
        assertEquals("\"8\"", accepts(decimal, "\"8.000\""))
        assertEquals("\"1.5\"", accepts(decimal, "\"1.50\""))
        assertEquals("\"100\"", accepts(decimal, "\"100\""))
        assertEquals("\"-2.5\"", accepts(decimal, "\"-2.50\""))
        assertEquals("\"1.123456\"", accepts(decimal, "\"1.123456\""))
        assertEquals("\"0.123456\"", accepts(decimal, "\"0.1234560\""))
    }

    @Test
    fun `decimal accepts exactly twenty integer digits`() {
        val decimal = def(DECIMAL)
        assertEquals(
            "\"12345678901234567890\"",
            accepts(decimal, "\"12345678901234567890\""),
        )
        refuses(decimal, "\"123456789012345678901\"")
    }

    @Test
    fun `zero of any scale or sign canonicalises to a single zero`() {
        val decimal = def(DECIMAL)
        listOf("\"0\"", "\"0.0\"", "\"0.0000\"", "\"-0\"", "\"-0.000\"", "\"000\"").forEach {
            assertEquals("\"0\"", accepts(decimal, it), it)
        }
    }

    @Test
    fun `decimal refuses a JSON number, an exponent and a scale above six`() {
        val decimal = def(DECIMAL)
        listOf(
            "8",
            "8.5",
            "\"8e2\"",
            "\"8E2\"",
            "\"+8\"",
            "\"1.1234567\"",
            "\"\"",
            "\"abc\"",
            "\"1,5\"",
            "\"123456789012345678901\"",
            "null",
            "true",
        ).forEach { refuses(decimal, it) }
    }

    @Test
    fun `decimal bounds are inclusive`() {
        val decimal = def(DECIMAL, minimum = BigDecimal.ZERO, maximum = BigDecimal.TEN)
        assertEquals("\"0\"", accepts(decimal, "\"0.00\""))
        assertEquals("\"10\"", accepts(decimal, "\"10.0\""))
        listOf("\"10.01\"", "\"-0.5\"").forEach { refuses(decimal, it) }
    }

    @Test
    fun `percent is a decimal string of at most four places between zero and one hundred`() {
        val percent = def(PERCENT)
        assertEquals("\"8\"", accepts(percent, "\"8.000\""))
        assertEquals("\"15.5\"", accepts(percent, "\"15.50\""))
        assertEquals("\"0\"", accepts(percent, "\"0.00\""))
        assertEquals("\"100\"", accepts(percent, "\"100\""))
        assertEquals("\"0.1234\"", accepts(percent, "\"0.1234\""))
        assertEquals("\"0.0001\"", accepts(percent, "\"0.0001\""))
        listOf(
            "8",
            "\"100.01\"",
            "\"-1\"",
            "\"8e1\"",
            "\"1.12345\"",
            "\"\"",
            "null",
        ).forEach { refuses(percent, it) }
    }

    @Test
    fun `percent bounds may be narrowed explicitly`() {
        val percent = def(PERCENT, minimum = BigDecimal.ONE, maximum = BigDecimal("5"))
        assertEquals("\"1\"", accepts(percent, "\"1.00\""))
        listOf("\"0.99\"", "\"5.01\"").forEach { refuses(percent, it) }
    }

    @Test
    fun `money is an object with a positive amount in the currency's minor units`() {
        val money = def(MONEY)
        assertEquals(
            """{"amount":"10000000","currency":"TZS"}""",
            accepts(money, """{"currency":"TZS","amount":"10000000.00"}"""),
        )
        assertEquals(
            """{"amount":"10.5","currency":"KES"}""",
            accepts(money, """{"amount":"10.50","currency":"KES"}"""),
        )
        assertEquals(
            """{"amount":"10.55","currency":"KES"}""",
            accepts(money, """{"amount":"10.55","currency":"KES"}"""),
        )
        assertEquals(
            """{"amount":"1000","currency":"JPY"}""",
            accepts(money, """{"amount":"1000","currency":"JPY"}"""),
        )
        refuses(money, """{"amount":"1.5","currency":"JPY"}""")
        listOf(
            """{"amount":"0","currency":"TZS"}""",
            """{"amount":"-1","currency":"TZS"}""",
            """{"amount":"1.001","currency":"KES"}""",
            """{"amount":"1","currency":"XXX"}""",
            """{"amount":"1","currency":"XAU"}""",
            """{"amount":"1","currency":"tzs"}""",
            """{"amount":1,"currency":"TZS"}""",
            """{"amount":"1","currency":"TZS","note":"x"}""",
            """{"amount":"1"}""",
            """{"currency":"TZS"}""",
            "\"TZS\"",
        ).forEach { refuses(money, it) }
    }

    @Test
    fun `money bounds apply to the amount`() {
        val money = def(MONEY, minimum = BigDecimal.ONE, maximum = BigDecimal("1000"))
        assertEquals(
            """{"amount":"1000","currency":"TZS"}""",
            accepts(money, """{"amount":"1000.00","currency":"TZS"}"""),
        )
        refuses(money, """{"amount":"1001","currency":"TZS"}""")
    }

    @Test
    fun `month day is a real day and month written dd-MM, never 29-02`() {
        val monthDay = def(MONTH_DAY)
        assertEquals("\"01-01\"", accepts(monthDay, "\"01-01\""))
        assertEquals("\"31-12\"", accepts(monthDay, "\"31-12\""))
        assertEquals("\"28-02\"", accepts(monthDay, "\"28-02\""))
        listOf(
            "\"1-1\"",
            "\"31-04\"",
            "\"29-02\"",
            "\"00-01\"",
            "\"01-13\"",
            "\"2025-01-01\"",
            "\"01/01\"",
            "\"\"",
            "1",
        ).forEach { refuses(monthDay, it) }
    }

    @Test
    fun `language is a two-letter ISO code in lower case`() {
        val language = def(LANGUAGE)
        assertEquals("\"en\"", accepts(language, "\"en\""))
        assertEquals("\"sw\"", accepts(language, "\"sw\""))
        listOf("\"EN\"", "\"eng\"", "\"xx\"", "\"e n\"", "\"\"", "1", "\"\\u0000\"")
            .forEach { refuses(language, it) }
    }

    @Test
    fun `language list keeps its order and holds distinct codes within its item bounds`() {
        val languages = def(LANGUAGE_LIST).copy(minimumItems = 1, maximumItems = 3)
        assertEquals("""["sw","en"]""", accepts(languages, """["sw","en"]"""))
        assertEquals("""["en"]""", accepts(languages, """["en"]"""))
        assertEquals(
            """["en","fr","de"]""",
            accepts(languages, """["en","fr","de"]"""),
        )
        listOf(
            "[]",
            """["en","en"]""",
            """["en","fr","de","it"]""",
            """["en",1]""",
            """["EN"]""",
            """["en","xx"]""",
            "\"en\"",
        ).forEach { refuses(languages, it) }
    }

    @Test
    fun `currency is an ISO 4217 code of a currency with minor units`() {
        val currency = def(CURRENCY)
        assertEquals("\"TZS\"", accepts(currency, "\"TZS\""))
        assertEquals("\"USD\"", accepts(currency, "\"USD\""))
        listOf("\"tzs\"", "\"XXX\"", "\"XAU\"", "\"TZ\"", "\"\"", "\"EURO\"", "1")
            .forEach { refuses(currency, it) }
    }

    @Test
    fun `timezone is an IANA region identifier`() {
        val timezone = def(TIMEZONE)
        assertEquals("\"UTC\"", accepts(timezone, "\"UTC\""))
        assertEquals(
            "\"Africa/Dar_es_Salaam\"",
            accepts(timezone, "\"Africa/Dar_es_Salaam\""),
        )
        listOf("\"+03:00\"", "\"EAT\"", "\"Africa/Atlantis\"", "\"\"", "1")
            .forEach { refuses(timezone, it) }
    }

    @Test
    fun `a single enum value is one of its allowed values`() {
        val identity = def(ENUM, allowedValues = listOf("NATIONAL_ID", "PASSPORT"))
        assertEquals("\"PASSPORT\"", accepts(identity, "\"PASSPORT\""))
        listOf("\"X\"", "\"passport\"", "[\"PASSPORT\"]", "1", "null")
            .forEach { refuses(identity, it) }
    }

    @Test
    fun `an enum list holds distinct allowed members in declaration order`() {
        val days =
            def(ENUM, allowedValues = DayOfWeek.entries.map { it.name })
                .copy(list = true, minimumItems = 0, maximumItems = 6)
        assertEquals("""["SATURDAY","SUNDAY"]""", accepts(days, """["SUNDAY","SATURDAY"]"""))
        assertEquals("[]", accepts(days, "[]"))
        assertEquals(
            """["MONDAY","TUESDAY","WEDNESDAY","THURSDAY","FRIDAY","SATURDAY"]""",
            accepts(days, """["SATURDAY","FRIDAY","THURSDAY","WEDNESDAY","TUESDAY","MONDAY"]"""),
        )
        listOf(
            """["SUNDAY","SUNDAY"]""",
            """["FUNDAY"]""",
            "\"SUNDAY\"",
            DayOfWeek.entries.joinToString(",", "[", "]") { "\"${it.name}\"" },
        ).forEach { refuses(days, it) }
    }

    @Test
    fun `a refusal names the key and the rule, never the submitted value`() {
        val timezone = def(TIMEZONE)
        val node = assertNotNull(CanonicalJson.parseOrNull("\"Zzq/Quux-41\""))
        val refused = assertIs<ValueCheck.Refused>(ParameterValueRules.check(timezone, node))
        assertFalse(refused.detail.contains("Zzq"), refused.detail)
        assertFalse(refused.detail.contains("41"), refused.detail)
    }

    @Test
    fun `a definition rejects an inconsistent shape`() {
        listOf<() -> Unit>(
            { def(ENUM) },
            { def(BOOLEAN, allowedValues = listOf("A")) },
            { def(ENUM, allowedValues = listOf("A", "A")) },
            { def(PERCENT).copy(list = true) },
            { def(PERCENT).copy(minimumItems = 0, maximumItems = 2) },
            { def(BOOLEAN, minimum = BigDecimal.ONE) },
            { def(DECIMAL, minimum = BigDecimal.TEN, maximum = BigDecimal.ONE) },
            { def(LANGUAGE_LIST).copy(minimumItems = 3, maximumItems = 2) },
            { def(LANGUAGE_LIST).copy(minimumItems = -1) },
            { def(BOOLEAN).copy(key = "Sample") },
            { def(BOOLEAN).copy(key = "a") },
            { def(BOOLEAN).copy(owningEpic = "X") },
            { def(BOOLEAN).copy(citationForms = emptySet()) },
        ).forEach { build -> assertFailsWith<IllegalArgumentException> { build() } }
    }

    @Test
    fun `an overflowing exponent is refused as an invalid value that echoes nothing`() {
        val check =
            RegulatoryParameterCatalog.check(
                ProposedParameter(
                    parameterKey = RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT,
                    valueType = null,
                    valueJson = "1e9999999999",
                    sourceCitation = "GN 675 of 2019, reg 46(1)",
                ),
            )
        assertNull(check.parameter)
        val violation = check.violations.single()
        assertEquals(RegulatoryParameterErrors.VALUE_INVALID, violation.code)
        assertFalse(violation.detail.contains("9999999999"), violation.detail)
        assertFalse(violation.detail.contains("1e9999999999"), violation.detail)
    }

    @Test
    fun `a canonical value is stable under a second canonicalisation`() {
        val decimal = def(DECIMAL)
        val once = accepts(decimal, "\"0012.3400\"")
        assertEquals(once, accepts(decimal, once))
    }
}
