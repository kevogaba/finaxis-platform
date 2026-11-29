package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.config.AccountingProperties
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Where a reconciliation's tolerance comes from, and how the evidence names it (#362). */
class ReconciliationTolerancePolicyTests {
    @Test
    fun `the default is exact equality, named EXACT`() {
        val tolerance = ReconciliationTolerancePolicy(AccountingProperties()).current()

        assertEquals(0, tolerance.amount.signum())
        assertEquals(ToleranceSource.EXACT, tolerance.source)
    }

    @Test
    fun `a zero configured at any scale is still exact`() {
        listOf("0", "0.00", "0.000000").forEach { zero ->
            val policy =
                ReconciliationTolerancePolicy(
                    AccountingProperties(reconciliationTolerance = BigDecimal(zero)),
                )

            assertEquals(ToleranceSource.EXACT, policy.current().source, zero)
        }
    }

    @Test
    fun `a configured tolerance is named CONFIGURED and stored at the evidence scale`() {
        val tolerance =
            ReconciliationTolerancePolicy(
                AccountingProperties(reconciliationTolerance = BigDecimal("0.5")),
            ).current()

        assertEquals(ToleranceSource.CONFIGURED, tolerance.source)
        assertEquals(BigDecimal("0.500000"), tolerance.amount)
    }

    @Test
    fun `a tolerance and its source cannot disagree`() {
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal("0.5"), ToleranceSource.EXACT)
        }
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal.ZERO, ToleranceSource.CONFIGURED)
        }
        assertFailsWith<IllegalArgumentException> {
            ReconciliationTolerance(BigDecimal("-0.01"), ToleranceSource.CONFIGURED)
        }
    }
}
