package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.MarketBusinessDates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [JooqMarketBusinessDates] (#509 decision I, ADR 0060 Q2): the greatest business date of any
 * tenant whose country is the market. Tenants of market `XB` are created only in this class, and
 * `XI` (another market) likewise; `XZ` is never given a tenant, so it stands for a market with
 * none.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqMarketBusinessDatesIntegrationTests(
    private val marketBusinessDates: MarketBusinessDates,
    organisationProvisioningService: OrganisationProvisioningService,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val ownerDsl = database.ownerDsl

    @Test
    fun `a market with no tenant has no business date`() {
        assertNull(marketBusinessDates.greatestBusinessDateIn(EMPTY_MARKET))
    }

    @Test
    fun `a market answers the greatest business date of its own tenants`() {
        tenantIn(MARKET, LocalDate.of(2042, 1, 5))
        tenantIn(MARKET, LocalDate.of(2042, 1, 7))

        assertEquals(LocalDate.of(2042, 1, 7), marketBusinessDates.greatestBusinessDateIn(MARKET))
    }

    @Test
    fun `another market's tenant does not count`() {
        tenantIn(MARKET, LocalDate.of(2042, 1, 7))
        tenantIn(OTHER_MARKET, LocalDate.of(2042, 3, 1))

        assertEquals(LocalDate.of(2042, 1, 7), marketBusinessDates.greatestBusinessDateIn(MARKET))
        assertEquals(
            LocalDate.of(2042, 3, 1),
            marketBusinessDates.greatestBusinessDateIn(OTHER_MARKET),
        )
    }

    /** Creates an ACTIVE tenant, moves it to [market] and sets its business date, as the owner. */
    private fun tenantIn(
        market: String,
        businessDate: LocalDate,
    ) {
        val actor = tenants.createPlatformOperator("market-$market")
        val organisationId = tenants.createActiveOrganisation("market-$market", actor)
        ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, market)
            .where(ORGANISATION.ID.eq(organisationId))
            .execute()
        ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, businessDate)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
            .execute()
    }

    private companion object {
        const val MARKET = "XB"
        const val OTHER_MARKET = "XI"
        const val EMPTY_MARKET = "XZ"
    }
}
