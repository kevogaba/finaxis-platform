package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.regulatory.application.packs.MarketBusinessDates
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [JooqMarketBusinessDates] (#509 decision I, ADR 0060 Q2, narrowed by #512 decision P): the
 * greatest business date of the tenants bound to a pack. Every assertion is per pack: a market
 * holds tenants bound to several packs, so the answer is never a count over all bindings. The
 * tenants and packs are of the reserved market `XS`, dated in the reserved year 2057.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqMarketBusinessDatesIntegrationTests(
    private val marketBusinessDates: MarketBusinessDates,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)

    @Test
    fun `a pack no tenant is bound to has no business date, even with a tenant of its market`() {
        val pack = support.insertPack(MARKET)
        tenantIn(MARKET, LocalDate.of(2057, 6, 1))

        assertNull(greatestOf(pack))
    }

    @Test
    fun `a tenant bound by an ACTIVE binding counts its business date`() {
        val pack = support.insertPack(MARKET)
        val tenant = tenantIn(MARKET, LocalDate.of(2057, 3, 10))
        support.insertBinding(
            tenant,
            pack,
            RegulatoryBindingStatus.ACTIVE.name,
            effectiveFrom = LocalDate.of(2057, 1, 1),
        )

        assertEquals(LocalDate.of(2057, 3, 10), greatestOf(pack))
    }

    @Test
    fun `a tenant whose binding has ended still counts its business date`() {
        val pack = support.insertPack(MARKET)
        val tenant = tenantIn(MARKET, LocalDate.of(2057, 5, 1))
        support.insertBinding(
            tenant,
            pack,
            RegulatoryBindingStatus.ENDED.name,
            effectiveFrom = LocalDate.of(2057, 1, 1),
            effectiveTo = LocalDate.of(2057, 4, 30),
        )

        assertEquals(LocalDate.of(2057, 5, 1), greatestOf(pack))
    }

    @Test
    fun `a tenant with a pending binding does not count its business date`() {
        val pack = support.insertPack(MARKET)
        val tenant = tenantIn(MARKET, LocalDate.of(2057, 7, 1))
        support.insertBinding(
            tenant,
            pack,
            RegulatoryBindingStatus.PENDING_APPROVAL.name,
            effectiveFrom = null,
        )

        assertNull(greatestOf(pack))
    }

    @Test
    fun `the greatest date is over the tenants bound to the pack and no other pack's`() {
        val pack = support.insertPack(MARKET)
        val other = support.insertPack(MARKET)
        val early = tenantIn(MARKET, LocalDate.of(2057, 2, 1))
        support.insertBinding(
            early,
            pack,
            RegulatoryBindingStatus.ACTIVE.name,
            effectiveFrom = LocalDate.of(2057, 1, 1),
        )
        val late = tenantIn(MARKET, LocalDate.of(2057, 8, 1))
        support.insertBinding(
            late,
            other,
            RegulatoryBindingStatus.ACTIVE.name,
            effectiveFrom = LocalDate.of(2057, 1, 1),
        )
        tenantIn(MARKET, LocalDate.of(2057, 12, 1))

        assertEquals(LocalDate.of(2057, 2, 1), greatestOf(pack))
        assertEquals(LocalDate.of(2057, 8, 1), greatestOf(other))
    }

    private fun greatestOf(packId: UUID) = marketBusinessDates.greatestBusinessDateOfBound(packId)

    /**
     * Writes an ACTIVE tenant of [market] with its business date set to [businessDate], as the
     * owner, and returns its id. The tenant is not built through the provisioning service: that
     * would bind it to the deployment's pack (Task 9), overlapping the bindings of this test.
     */
    private fun tenantIn(
        market: String,
        businessDate: LocalDate,
    ): UUID {
        val organisationId = support.insertOrganisation(market = market, status = "ACTIVE")
        support.insertBusinessDate(organisationId, businessDate)
        return organisationId
    }

    private companion object {
        const val MARKET = "XS"
    }
}
