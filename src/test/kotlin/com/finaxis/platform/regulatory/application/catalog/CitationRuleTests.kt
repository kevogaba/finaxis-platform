package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.common.application.InvalidOperationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CitationRuleTests {
    private val instrument = setOf(CitationForm.INSTRUMENT)
    private val decision = setOf(CitationForm.DECISION)

    @Test
    fun `decision citations are recognised and everything else is an instrument`() {
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060 W7"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060 Q3, languages"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("owner decision 17-12-2026"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("GN 675 of 2019, reg 46(1)"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("ISO 4217"))
        assertEquals(CitationForm.INSTRUMENT, CitationRule.formOf("Banking Act 2006 s.12"))
        assertNull(CitationRule.formOf(" \t"))
    }

    @Test
    fun `a text that claims a decision is a decision even when its form is not strict`() {
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0059 D1"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("owner decision 31-02-2026"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("owner decision 2026-12-17"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("Owner decision 17-12-2026"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("per owner decision 17-12-2026"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR-0060 W7"))
        assertEquals(CitationForm.DECISION, CitationRule.formOf("ADR 0060 w7"))
    }

    @Test
    fun `the strict decision forms are accepted by a decision key`() {
        assertNull(CitationRule.check("k", "ADR 0060 D1", decision))
        assertNull(CitationRule.check("k", "ADR 0061 A5", decision))
        assertNull(CitationRule.check("k", "ADR 0061 B6", decision))
        assertNull(CitationRule.check("k", "owner decision 17-12-2026", decision))
    }

    @Test
    fun `a malformed decision citation is refused even by a key that accepts decisions`() {
        listOf(
            "ADR 0059 D1",
            "ADR 0060",
            "owner decision 31-02-2026",
            "Owner decision 17-12-2026",
            "owner decision 17/12/2026",
            "ADR 0060 w7",
            "ADR-0060 W7",
            "per owner decision 17-12-2026",
            "ADR 0061 Q1",
            "ADR 0061",
            "ADR 0062 D1",
            "ADR 0060 A5",
        ).forEach { citation ->
            assertEquals(
                RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                CitationRule.check("k", citation, decision)?.code,
                citation,
            )
        }
    }

    @Test
    fun `a decision citation is refused for an instrument-only key`() {
        listOf(
            "ADR 0059 D1",
            "ADR 0060",
            "owner decision 31-02-2026",
            "owner decision 2026-12-17",
            "Owner decision 17-12-2026",
            "owner decision 17/12/2026",
            "ADR 0060 w7",
            "ADR-0060 W7",
            "per owner decision 17-12-2026",
            "ADR 0060 D1",
            "owner decision 17-12-2026",
        ).forEach { citation ->
            assertEquals(
                RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
                CitationRule.check("k", citation, instrument)?.code,
                citation,
            )
        }
    }

    @Test
    fun `a real instrument is accepted by an instrument key`() {
        assertNull(CitationRule.check("k", "Banking Act 2006 s.12", instrument))
        assertNull(CitationRule.check("k", "GN 675 of 2019, reg 46(1)", instrument))
    }

    @Test
    fun `missing, oversized and wrongly formed citations are named`() {
        assertEquals(
            RegulatoryParameterErrors.CITATION_MISSING,
            CitationRule.check("k", "  ", instrument)?.code,
        )
        assertEquals(
            RegulatoryParameterErrors.CITATION_TOO_LONG,
            CitationRule.check("k", "x".repeat(501), instrument)?.code,
        )
        assertEquals(
            RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED,
            CitationRule.check("k", "owner decision 17-12-2026", instrument)?.code,
        )
        assertNull(CitationRule.check("k", "x".repeat(500), instrument))
        assertEquals("k", CitationRule.check("k", "", instrument)?.parameterKey)
    }

    @Test
    fun `the length is measured in code points, not UTF-16 units`() {
        // 1000 UTF-16 units but 500 code points: at the limit, so it passes.
        assertNull(CitationRule.check("k", "😀".repeat(500), instrument))
        assertEquals(
            RegulatoryParameterErrors.CITATION_TOO_LONG,
            CitationRule.check("k", "😀".repeat(501), instrument)?.code,
        )
    }

    @Test
    fun `a citation holding a NUL character is refused without echoing it`() {
        listOf(
            "GN 675\u0000 of 2019" to instrument,
            "\u0000" to instrument,
            "ADR 0060 W7\u0000" to decision,
        ).forEach { (citation, accepted) ->
            val violation = assertNotNull(CitationRule.check("k", citation, accepted), citation)
            assertEquals(RegulatoryParameterErrors.CITATION_FORM_NOT_ALLOWED, violation.code)
            assertFalse(violation.detail.contains('\u0000'), citation)
            assertFalse(violation.detail.contains("GN 675"), citation)
        }
    }

    @Test
    fun `requireNone throws the first violation's code and counts the rest`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                listOf(
                    ParameterViolation(
                        "a",
                        RegulatoryParameterErrors.KEY_UNKNOWN,
                        "Unknown parameter key a.",
                    ),
                    ParameterViolation(
                        "b",
                        RegulatoryParameterErrors.VALUE_INVALID,
                        "b is invalid.",
                    ),
                ).requireNone()
            }
        assertEquals(RegulatoryParameterErrors.KEY_UNKNOWN, failure.code)
        assertEquals("Unknown parameter key a. (and 1 more)", failure.safeDetail)
        emptyList<ParameterViolation>().requireNone()
    }
}
