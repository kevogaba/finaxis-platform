package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.adapter.outbound.regulatory.RegulatoryReserveMinimumPolicy
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** R4: no refusal of the policy is swallowed, a missing legal value is never assumed. */
class RegulatoryReserveMinimumPolicyTests {
    @Test
    fun `every refusal of the policy propagates, a missing binding and value included`() {
        listOf(
            RegulatoryPolicyErrors.bindingMissing,
            RegulatoryPolicyErrors.parameterMissing("reserve_transfer_min_of_surplus"),
        ).forEach { refusal ->
            val adapter = RegulatoryReserveMinimumPolicy(refusing(refusal))

            val thrown =
                assertFailsWith<ApplicationException> {
                    adapter.on(uuidV7(), LocalDate.of(2027, 1, 20))
                }

            assertSame(refusal, thrown)
        }
    }

    private fun refusing(refusal: ApplicationException) =
        object : RegulatoryPolicy {
            override fun forTenant(
                organisationId: java.util.UUID,
                businessDate: LocalDate,
            ): PolicySnapshot = throw refusal

            override fun forPack(
                packCode: String,
                date: LocalDate,
            ): PolicySnapshot = throw refusal
        }
}
