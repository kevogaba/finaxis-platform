package com.finaxis.platform.regulatory.adapter.inbound.startup

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqDeploymentTenantStore
import com.finaxis.platform.regulatory.application.deployment.DeploymentTenantReport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.config.DeploymentMarketsProperties
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Import
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.LocalDate
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The deployment start-up checks (#514) tested both ways against a Flyway-migrated scratch
 * database, connected as the application login role (the pool's role in production).
 *
 * Each case starts an [ApplicationContextRunner] that holds only the check, its report, the store,
 * the properties and a [DSLContext] over the scratch database, so the database's own state decides
 * the outcome. The scratch database holds `PLATFORM` and the bootstrap tenant `FINAXIS-LOCAL`
 * (`KE`, `ACTIVE`, bound by `V67` to `KE-SASRA-NWDT`), plus what a case plants: `QN` and `QM`
 * tenants, and a `KE` tenant only where a case needs an unbound one. Each case removes what it
 * planted in `finally`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeploymentTenantStartupCheckIntegrationTests {
    private lateinit var scratch: IsolatedPostgresDatabase
    private lateinit var support: RegulatoryBindingTestSupport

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
        support = RegulatoryBindingTestSupport(scratch.ownerDsl, scratch.ownerDsl)
    }

    @AfterAll
    fun dropDatabase() = scratch.close()

    @Test
    fun `a deployment that serves the bootstrap tenant's market starts`() {
        assertNull(startWith(markets = "KE"))
    }

    @Test
    fun `a deployment that does not serve a live tenant's market refuses to start`() {
        val failure = startWith(markets = "QM")

        val message = messageOf(failure)
        assertTrue("market-check" in message, message)
        assertTrue("KE ACTIVE: 1" in message, message)
        assertTrue("country-deployments.md" in message, message)
        assertTrue("FINAXIS-LOCAL" !in message && "Finaxis Local" !in message, message)
    }

    @Test
    fun `WARN starts the same deployment`() {
        assertNull(startWith("QM", "finaxis.deployment.market-check=WARN"))
    }

    @Test
    fun `OFF starts the same deployment`() {
        assertNull(startWith("QM", "finaxis.deployment.market-check=OFF"))
    }

    @Test
    fun `a deprovisioned tenant outside the markets does not refuse the start`() {
        val tenant = support.insertOrganisation(market = "QN", status = "DEPROVISIONED")
        try {
            assertNull(startWith(markets = "KE"))
        } finally {
            scratch.ownerDsl
                .deleteFrom(ORGANISATION)
                .where(ORGANISATION.ID.eq(tenant))
                .execute()
        }
    }

    @Test
    fun `the bound bootstrap tenant starts under binding-check FAIL`() {
        assertNull(startWith("KE", "finaxis.deployment.binding-check=FAIL"))
    }

    @Test
    fun `an unbound live tenant warns by default and FAIL refuses while it is unbound`() {
        val tenant = support.insertOrganisation(market = "KE", status = "ACTIVE")
        support.insertBusinessDate(tenant, BUSINESS_DATE_OF_CASE)
        try {
            assertNull(startWith("KE"))

            val message = messageOf(startWith("KE", "finaxis.deployment.binding-check=FAIL"))

            assertTrue("binding-check" in message, message)
            assertTrue("1 active or suspended tenant(s)" in message, message)
        } finally {
            scratch.ownerDsl
                .deleteFrom(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant))
                .execute()
            scratch.ownerDsl
                .deleteFrom(ORGANISATION)
                .where(ORGANISATION.ID.eq(tenant))
                .execute()
        }
    }

    @Test
    fun `binding-check FAIL starts once every live tenant is bound`() {
        assertNull(startWith("KE", "finaxis.deployment.binding-check=FAIL"))
    }

    /** Starts the check's context with `finaxis.deployment.markets=[markets]` plus [extra]. */
    private fun startWith(
        markets: String,
        vararg extra: String,
    ): Throwable? {
        var failure: Throwable? = null
        ApplicationContextRunner()
            .withUserConfiguration(DeploymentCheckOnly::class.java)
            .withBean(
                DSLContext::class.java,
                { DSL.using(scratchDataSource(), SQLDialect.POSTGRES) },
            ).withPropertyValues("finaxis.deployment.markets=$markets", *extra)
            .run { context -> failure = context.startupFailure }
        return failure
    }

    private fun scratchDataSource() =
        DriverManagerDataSource(scratch.jdbcUrl, scratch.username, scratch.password)

    private fun messageOf(failure: Throwable?): String =
        generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    private companion object {
        /** The business date an unbound case plants for its tenant. */
        val BUSINESS_DATE_OF_CASE: LocalDate = LocalDate.of(2026, 6, 1)
    }
}

/**
 * The check, its report, the store and the properties, nothing else. Not a `@Configuration`: nested
 * in the test class it would replace the `@SpringBootTest` application, and top-level the component
 * scan would find it.
 */
@EnableConfigurationProperties(DeploymentMarketsProperties::class)
@Import(
    DeploymentTenantStartupCheck::class,
    DeploymentTenantReport::class,
    JooqDeploymentTenantStore::class,
)
class DeploymentCheckOnly
