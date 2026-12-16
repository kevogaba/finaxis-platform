package com.finaxis.platform.accounting.config

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The proof sweep's typed bounds refuse a value that would disable or invert them (#450, #451). */
class AccountingProofSweepPropertiesTests {
    @Test
    fun `the defaults are the documented ones`() {
        val defaults = AccountingProofSweepProperties()

        assertEquals(100_000, defaults.numberingWindowEntries)
        assertEquals(1, defaults.projectionLagDays)
    }

    @Test
    fun `the numbering window is at least one number and at most a million`() {
        listOf(0, -1, 1_000_001).forEach {
            assertFailsWith<IllegalArgumentException>("$it") {
                AccountingProofSweepProperties(numberingWindowEntries = it)
            }
        }
        listOf(1, 1_000_000).forEach {
            assertEquals(
                it,
                AccountingProofSweepProperties(numberingWindowEntries = it).numberingWindowEntries,
            )
        }
    }

    @Test
    fun `the projection lag bound is zero to the longest proof window`() {
        listOf(-1, AccountingProofSweepProperties.MAXIMUM_WINDOW_DAYS + 1).forEach {
            assertFailsWith<IllegalArgumentException>("$it") {
                AccountingProofSweepProperties(projectionLagDays = it)
            }
        }
        listOf(0, AccountingProofSweepProperties.MAXIMUM_WINDOW_DAYS).forEach {
            assertEquals(
                it,
                AccountingProofSweepProperties(projectionLagDays = it).projectionLagDays,
            )
        }
    }
}
