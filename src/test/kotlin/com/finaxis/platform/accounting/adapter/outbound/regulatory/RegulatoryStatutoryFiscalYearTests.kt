package com.finaxis.platform.accounting.adapter.outbound.regulatory

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Which policy refusals leave the fiscal year free. A snapshot cannot be constructed outside
 * `regulatory`, so the present value is proved by `FiscalYearStatutoryStartIntegrationTests`.
 */
class RegulatoryStatutoryFiscalYearTests {
    @Test
    fun `an unbound tenant may use any layout`() {
        assertNull(startWhenPolicyRefuses(RegulatoryPolicyErrors.bindingMissing))
    }

    @Test
    fun `a pack without a financial year start allows any layout`() {
        assertNull(
            startWhenPolicyRefuses(
                RegulatoryPolicyErrors.parameterMissing("financial_year_start"),
            ),
        )
    }

    @Test
    fun `a pack with no version in force still refuses the year`() {
        val refused =
            assertFailsWith<ApplicationException> {
                startWhenPolicyRefuses(RegulatoryPolicyErrors.packVersionMissing)
            }

        assertEquals(RegulatoryPolicyErrors.PACK_VERSION_MISSING, refused.code)
    }

    @Test
    fun `a version whose content does not match its approval still refuses the year`() {
        val refused =
            assertFailsWith<ApplicationException> {
                startWhenPolicyRefuses(RegulatoryPolicyErrors.contentMismatch)
            }

        assertEquals(RegulatoryPolicyErrors.CONTENT_MISMATCH, refused.code)
    }

    private fun startWhenPolicyRefuses(refusal: ApplicationException) =
        RegulatoryStatutoryFiscalYear(RefusingPolicy(refusal))
            .startFor(UUID.randomUUID(), LocalDate.of(2027, 1, 1))

    private class RefusingPolicy(
        private val refusal: ApplicationException,
    ) : RegulatoryPolicy {
        override fun forTenant(
            organisationId: UUID,
            businessDate: LocalDate,
        ): PolicySnapshot = throw refusal

        override fun forPack(
            packCode: String,
            date: LocalDate,
        ): PolicySnapshot = throw refusal
    }
}
