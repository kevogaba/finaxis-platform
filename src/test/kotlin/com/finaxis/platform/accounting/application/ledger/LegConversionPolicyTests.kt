package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.domain.JournalEntryType
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which journal types may carry the one FX-rounding line (ADR 0050, ADR 0061 D5 and #520).
 *
 * An opening journal rounds like a standard or manual one: its legs are converted at the rates
 * the batch declares, so a residue is a real rounding difference and the engine's bound judges
 * it. A revaluation and a year-end close keep their exemptions.
 */
class LegConversionPolicyTests {
    @Test
    fun `an opening journal is bounded by the FX-rounding rule, as a standard or manual one is`() {
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.OPENING))
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.APPROPRIATION))
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.STANDARD))
        assertTrue(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.MANUAL))
    }

    @Test
    fun `a revaluation and a year-end close are not bounded, and a reversal is not`() {
        assertFalse(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.REVALUATION))
        assertFalse(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.CLOSING))
        assertFalse(LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.REVERSAL))
    }
}
