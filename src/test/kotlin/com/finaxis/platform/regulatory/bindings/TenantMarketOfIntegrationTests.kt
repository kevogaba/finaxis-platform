package com.finaxis.platform.regulatory.bindings

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What [TenantRegulatoryBindings.marketOf] answers (#507, ADR 0060 Q16): the market of the pack a
 * tenant is bound to on a date, and null before the binding starts or when none is bound. Market
 * `XZ` and the years 2072 are reserved to this class; the rows are written by the owner.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantMarketOfIntegrationTests(
    private val bindings: TenantRegulatoryBindings,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)

    @Test
    fun `a bound tenant's market is its pack's, from the binding's start`() {
        val tenant = support.insertOrganisation(market = MARKET, status = "ACTIVE")
        val pack = support.insertPack(MARKET)
        support.insertBinding(tenant, pack, "ACTIVE", effectiveFrom = START)

        assertEquals(MARKET, bindings.marketOf(tenant, START))
        assertEquals(MARKET, bindings.marketOf(tenant, START.plusMonths(6)))
    }

    @Test
    fun `no market before the binding starts`() {
        val tenant = support.insertOrganisation(market = MARKET, status = "ACTIVE")
        support.insertBinding(tenant, support.insertPack(MARKET), "ACTIVE", effectiveFrom = START)

        assertNull(bindings.marketOf(tenant, START.minusDays(1)))
    }

    @Test
    fun `an unbound tenant has no market`() {
        val tenant = support.insertOrganisation(market = MARKET, status = "ACTIVE")

        assertNull(bindings.marketOf(tenant, START))
    }

    private companion object {
        const val MARKET = "XZ"
        val START: LocalDate = LocalDate.of(2072, 1, 1)
    }
}
