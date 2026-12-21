package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The read queries of the deployment start-up checks (#514) against a Flyway-migrated scratch
 * database, as the application login role. The store needs only a `DSLContext`, so the class
 * owns its database: the tenants it plants (in the reserved market `QM`) are seen by no other
 * test, and the bootstrap tenant `FINAXIS-LOCAL` (`KE`, bound by `V67`) is the only other row.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JooqDeploymentTenantStoreIntegrationTests {
    private lateinit var scratch: IsolatedPostgresDatabase
    private lateinit var support: RegulatoryBindingTestSupport
    private lateinit var store: JooqDeploymentTenantStore

    @BeforeAll
    fun migratedDatabase() {
        scratch = SharedTestContainers.newDatabase()
        val (user, password) = SharedTestContainers.superuser
        Flyway
            .configure()
            .configuration(
                mapOf(
                    "flyway.postgresql.transactional.lock" to "false",
                    "flyway.placeholders.app-role" to SharedTestContainers.APP_ROLE,
                ),
            ).dataSource(scratch.jdbcUrl, user, password)
            .locations("classpath:db/migration")
            .load()
            .migrate()
        val appDsl: DSLContext =
            DSL.using(
                DriverManagerDataSource(scratch.jdbcUrl, scratch.username, scratch.password),
                SQLDialect.POSTGRES,
            )
        store = JooqDeploymentTenantStore(appDsl)
        support = RegulatoryBindingTestSupport(appDsl, scratch.ownerDsl)
    }

    @AfterAll
    fun dropDatabase() = scratch.close()

    @Test
    fun `countOutside counts each country and status once`() {
        val activeBefore = outsideCount(QM, "ACTIVE")
        val archivedBefore = outsideCount(QM, "ARCHIVED")
        repeat(3) { support.insertOrganisation(market = QM, status = "ACTIVE") }
        support.insertOrganisation(market = QM, status = "ARCHIVED")

        val groups = store.countOutside(SERVED)

        assertEquals(activeBefore + 3, outsideCount(QM, "ACTIVE"))
        assertEquals(archivedBefore + 1, outsideCount(QM, "ARCHIVED"))
        assertEquals(1, groups.count { it.countryCode == QM && it.status == "ACTIVE" })
    }

    @Test
    fun `the platform organisation is never counted`() {
        val groups = store.countOutside(SERVED)

        assertTrue(groups.none { it.countryCode == PLATFORM_COUNTRY })
    }

    @Test
    fun `sampleOutside is ascending, bounded and filtered by status`() {
        val active = List(3) { support.insertOrganisation(market = QM, status = "ACTIVE") }
        val draft = support.insertOrganisation(market = QM, status = "DRAFT")

        val sample = store.sampleOutside(SERVED, setOf("ACTIVE"), 10_000)

        // PostgreSQL orders uuid values bytewise, which is the lower-case hex text's order; the
        // signed Kotlin UUID order differs and must not be compared against.
        assertEquals(sample.sortedBy { it.toString() }, sample)
        assertTrue(active.all { it in sample })
        assertFalse(draft in sample)
    }

    @Test
    fun `sampleOutside never returns more than its limit`() {
        repeat(3) { support.insertOrganisation(market = QM, status = "ACTIVE") }

        val sample = store.sampleOutside(SERVED, setOf("ACTIVE"), 2)

        assertEquals(2, sample.size)
    }

    @Test
    fun `an active tenant with a binding in force is bound`() {
        val tenant = plantActiveTenant()
        support.insertBinding(
            tenant,
            support.insertPack(QM),
            status = "ACTIVE",
            effectiveFrom = LocalDate.of(2026, 1, 1),
        )

        assertFalse(tenant in unbound())
    }

    @Test
    fun `countUnbound counts the tenants sampleUnbound returns`() {
        val before = store.countUnbound(BOUND)
        val tenant = plantActiveTenant()

        assertEquals(before + 1, store.countUnbound(BOUND))
        assertTrue(tenant in unbound())
    }

    @Test
    fun `a binding that ended before the business date leaves the tenant unbound`() {
        val tenant = plantActiveTenant()
        support.insertBinding(
            tenant,
            support.insertPack(QM),
            status = "ENDED",
            effectiveFrom = LocalDate.of(2026, 1, 1),
            effectiveTo = LocalDate.of(2026, 5, 1),
        )

        assertTrue(tenant in unbound())
    }

    @Test
    fun `a tenant without a business date is unbound`() {
        val tenant = support.insertOrganisation(market = QM, status = "ACTIVE")
        support.insertBinding(
            tenant,
            support.insertPack(QM),
            status = "ACTIVE",
            effectiveFrom = LocalDate.of(2026, 1, 1),
        )

        assertTrue(tenant in unbound())
    }

    @Test
    fun `a pending binding does not bind`() {
        val tenant = plantActiveTenant()
        support.insertBinding(
            tenant,
            support.insertPack(QM),
            status = RegulatoryBindingTestSupport.PENDING,
            effectiveFrom = LocalDate.of(2026, 1, 1),
        )

        assertTrue(tenant in unbound())
    }

    private fun plantActiveTenant(): UUID {
        val tenant = support.insertOrganisation(market = QM, status = "ACTIVE")
        support.insertBusinessDate(tenant, BUSINESS_DATE)
        return tenant
    }

    private fun unbound(): List<UUID> = store.sampleUnbound(BOUND, 10_000)

    private fun outsideCount(
        market: String,
        status: String,
    ): Long =
        store
            .countOutside(SERVED)
            .filter { it.countryCode == market && it.status == status }
            .sumOf { it.count }

    private companion object {
        /** The planted market: ISO 3166 user-assigned, used by no other test or seed. */
        const val QM = "QM"

        /** The market the scratch database's bootstrap tenant serves, so `QM` is outside it. */
        val SERVED = setOf("KE")

        /** The platform organisation's country, which no market check may count. */
        const val PLATFORM_COUNTRY = "ZZ"

        val BOUND = setOf("ACTIVE", "SUSPENDED")

        val BUSINESS_DATE: LocalDate = LocalDate.of(2026, 6, 1)
    }
}
