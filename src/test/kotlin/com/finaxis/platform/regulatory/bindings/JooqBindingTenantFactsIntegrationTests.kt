package com.finaxis.platform.regulatory.bindings

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.bindings.BindingTenantFacts
import com.finaxis.platform.regulatory.application.bindings.DeploymentMarkets
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [BindingTenantFacts] and the bound [DeploymentMarkets] against PostgreSQL (#512, ADR 0060 W2):
 * the tenant's country and status, its business date, and the absent cases, all read inside a
 * transaction as the binding rules read them. The tenants are of the reserved market `XO`, dated
 * in the reserved years, as the plan requires; `XW` is the market the test profile never serves.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqBindingTenantFactsIntegrationTests(
    private val facts: BindingTenantFacts,
    private val markets: DeploymentMarkets,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val support = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `the tenant's country and status are read as locked`() {
        val organisation = support.insertOrganisation(market = "XO", status = "ACTIVE")

        val tenant = transactions.execute { facts.lockShared(organisation) }

        assertEquals(organisation, tenant?.organisationId)
        assertEquals("XO", tenant?.countryCode)
        assertEquals("ACTIVE", tenant?.status)
    }

    @Test
    fun `the tenant is found without a lock, and reads outside a transaction too`() {
        val organisation = support.insertOrganisation(market = "XO", status = "ACTIVE")

        val found = facts.find(organisation)

        assertEquals(organisation, found?.organisationId)
        assertEquals("XO", found?.countryCode)
        assertEquals("ACTIVE", found?.status)
    }

    @Test
    fun `an unknown organisation reads as absent without a lock`() {
        assertNull(facts.find(uuidV7()))
    }

    @Test
    fun `the tenant's current business date is read as locked`() {
        val organisation = support.insertOrganisation(market = "XO", status = "ACTIVE")
        support.insertBusinessDate(organisation, LocalDate.of(2053, 3, 1))

        val date = transactions.execute { facts.lockBusinessDate(organisation) }

        assertEquals(LocalDate.of(2053, 3, 1), date)
    }

    @Test
    fun `a tenant with no business date reads as none`() {
        val organisation = support.insertOrganisation(market = "XO", status = "DRAFT")

        val date = transactions.execute { facts.lockBusinessDate(organisation) }

        assertNull(date)
    }

    @Test
    fun `an unknown organisation reads as absent in both reads`() {
        val unknown = uuidV7()

        assertNull(transactions.execute { facts.lockShared(unknown) })
        assertNull(transactions.execute { facts.lockBusinessDate(unknown) })
    }

    @Test
    fun `a read outside a transaction is refused`() {
        val organisation = support.insertOrganisation(market = "XO", status = "ACTIVE")

        assertFailsWith<IllegalTransactionStateException> { facts.lockShared(organisation) }
        assertFailsWith<IllegalTransactionStateException> {
            facts.lockBusinessDate(organisation)
        }
    }

    @Test
    fun `the bound markets serve the test market and refuse a market never deployed`() {
        assertTrue(markets.serves("XO"))
        assertTrue(markets.serves("KE"))
        assertFalse(markets.serves("XW"))
    }
}
