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
 * Which policy refusals leave a tenant with no pack (#521, R6). A snapshot cannot be constructed
 * outside `regulatory`, so a pack with and without required schemes is proved by
 * `GlAccountClassificationIntegrationTests`.
 */
class RegulatoryReportingPackPolicyTests {
    @Test
    fun `an unbound tenant has no pack`() {
        assertNull(packWhenPolicyRefuses(RegulatoryPolicyErrors.bindingMissing))
    }

    @Test
    fun `a pack with no version in force is not read as no requirement`() {
        val refused =
            assertFailsWith<ApplicationException> {
                packWhenPolicyRefuses(RegulatoryPolicyErrors.packVersionMissing)
            }

        assertEquals(RegulatoryPolicyErrors.PACK_VERSION_MISSING, refused.code)
    }

    @Test
    fun `a version whose content does not match its approval is not read as no requirement`() {
        val refused =
            assertFailsWith<ApplicationException> {
                packWhenPolicyRefuses(RegulatoryPolicyErrors.contentMismatch)
            }

        assertEquals(RegulatoryPolicyErrors.CONTENT_MISMATCH, refused.code)
    }

    private fun packWhenPolicyRefuses(refusal: ApplicationException) =
        RegulatoryReportingPackPolicy(RefusingPolicy(refusal))
            .packOf(UUID.randomUUID(), LocalDate.of(2027, 1, 1))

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
