package com.finaxis.platform.regulatory.application.deployment

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.config.DeploymentMarketsProperties
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [DeploymentTenantReport] over a fake store: the live/terminal split and the queries it asks. */
class DeploymentTenantReportTests {
    private val properties = DeploymentMarketsProperties(listOf("KE", "TZ"))

    @Test
    fun `live statuses refuse and the rest warn`() {
        val store =
            FakeStore(
                groups =
                    LIVE.map { TenantGroup("QM", it, 1) } +
                        NON_LIVE.map { TenantGroup("QM", it, 1) },
            )

        val findings = DeploymentTenantReport(store, properties).markets()

        assertEquals(LIVE, findings.refused.map { it.status }.toSet())
        assertEquals(NON_LIVE, findings.warned.map { it.status }.toSet())
    }

    @Test
    fun `the store is asked for the configured markets and the live statuses`() {
        val store = FakeStore(groups = listOf(TenantGroup("QM", "ACTIVE", 1)))
        store.outsideIds = listOf(uuidV7())

        val findings = DeploymentTenantReport(store, properties).markets()

        assertEquals(listOf(setOf("KE", "TZ")), store.marketsAsked)
        assertEquals(listOf(setOf("ACTIVE")), store.sampleStatusesAsked)
        assertEquals(store.outsideIds, findings.refusedSample)
        assertTrue(findings.warned.isEmpty())
        assertTrue(findings.warnedSample.isEmpty(), "no sample is asked for an empty group")
    }

    @Test
    fun `each sample asks for exactly the statuses its own groups counted`() {
        val store =
            FakeStore(
                groups =
                    listOf(TenantGroup("QM", "DRAFT", 2), TenantGroup("QM", "ARCHIVED", 1)),
            )
        store.outsideIds = listOf(uuidV7())

        DeploymentTenantReport(store, properties).markets()

        assertEquals(listOf(setOf("DRAFT", "ARCHIVED")), store.sampleStatusesAsked)
    }

    @Test
    fun `bindings asks for ACTIVE and SUSPENDED with a sample of ten`() {
        val ids: List<UUID> = List(3) { uuidV7() }
        val store = FakeStore(unbound = 3, unboundIds = ids)

        val findings = DeploymentTenantReport(store, properties).bindings()

        assertEquals(listOf(setOf("ACTIVE", "SUSPENDED")), store.unboundStatusesAsked)
        assertEquals(listOf(setOf("ACTIVE", "SUSPENDED")), store.unboundSampleStatusesAsked)
        assertEquals(listOf(10), store.unboundLimits)
        assertEquals(BindingFindings(unbound = 3, sample = ids), findings)
    }

    private class FakeStore(
        private val groups: List<TenantGroup> = emptyList(),
        private val unbound: Long = 0,
        var outsideIds: List<UUID> = emptyList(),
        private val unboundIds: List<UUID> = emptyList(),
    ) : DeploymentTenantStore {
        val marketsAsked = mutableListOf<Set<String>>()
        val sampleStatusesAsked = mutableListOf<Set<String>>()
        val unboundStatusesAsked = mutableListOf<Set<String>>()
        val unboundSampleStatusesAsked = mutableListOf<Set<String>>()
        val unboundLimits = mutableListOf<Int>()

        override fun countOutside(markets: Set<String>): List<TenantGroup> {
            marketsAsked += markets
            return groups
        }

        override fun sampleOutside(
            markets: Set<String>,
            statuses: Set<String>,
            limit: Int,
        ): List<UUID> {
            sampleStatusesAsked += statuses
            return outsideIds
        }

        override fun countUnbound(statuses: Set<String>): Long {
            unboundStatusesAsked += statuses
            return unbound
        }

        override fun sampleUnbound(
            statuses: Set<String>,
            limit: Int,
        ): List<UUID> {
            unboundSampleStatusesAsked += statuses
            unboundLimits += limit
            return unboundIds
        }
    }

    private companion object {
        val LIVE = setOf("PROVISIONING", "ACTIVE", "SUSPENDED", "DEPROVISIONING")
        val NON_LIVE = setOf("DRAFT", "PENDING_APPROVAL", "REJECTED", "DEPROVISIONED", "ARCHIVED")
    }
}
