package com.finaxis.platform.regulatory.adapter.inbound.startup

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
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
import java.util.UUID
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The deployment start-up checks (#514) tested both ways against a Flyway-migrated scratch
 * database, connected as the application login role (the pool's role in production).
 *
 * Each case starts an [ApplicationContextRunner] that holds only the check, its report, the store,
 * the properties and a [DSLContext] over the scratch database, so the database's own state decides
 * the outcome. The scratch database holds `PLATFORM` and the bootstrap tenant `FINAXIS-LOCAL`
 * (`KE`, `ACTIVE`, unbound), plus what a case plants: `QN` and `QM` tenants, never a `KE` one. Each
 * case removes what it planted in `finally`.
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
    fun `the unbound bootstrap tenant warns by default and FAIL refuses while it is unbound`() {
        assertNull(startWith(markets = "KE"))

        val message = messageOf(startWith("KE", "finaxis.deployment.binding-check=FAIL"))

        assertTrue("binding-check" in message, message)
        assertTrue("1 active or suspended tenant(s)" in message, message)
    }

    @Test
    fun `binding-check FAIL starts once every live tenant is bound`() {
        val packId = packIdOf("KE-SASRA-NWDT")
        val businessDateWasPlanted = plantBusinessDateIfMissing()
        val binding =
            support.insertBinding(
                BOOTSTRAP_TENANT,
                packId,
                status = "ACTIVE",
                effectiveFrom = BUSINESS_DATE_OF_CASE,
            )
        try {
            assertNull(startWith("KE", "finaxis.deployment.binding-check=FAIL"))
        } finally {
            scratch.ownerDsl
                .deleteFrom(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ID.eq(binding))
                .execute()
            if (businessDateWasPlanted) {
                scratch.ownerDsl
                    .deleteFrom(BUSINESS_DATE)
                    .where(BUSINESS_DATE.ORGANISATION_ID.eq(BOOTSTRAP_TENANT))
                    .execute()
            }
        }
    }

    /** Plants the bootstrap tenant's business date if it has none; true when it did. */
    private fun plantBusinessDateIfMissing(): Boolean {
        val present =
            scratch.ownerDsl.fetchExists(
                BUSINESS_DATE,
                BUSINESS_DATE.ORGANISATION_ID.eq(BOOTSTRAP_TENANT),
            )
        if (!present) {
            support.insertBusinessDate(BOOTSTRAP_TENANT, BUSINESS_DATE_OF_CASE)
        }
        return !present
    }

    private fun packIdOf(code: String): UUID =
        checkNotNull(
            scratch.ownerDsl
                .select(REGULATORY_PACK.ID)
                .from(REGULATORY_PACK)
                .where(REGULATORY_PACK.PACK_CODE.eq(code))
                .fetchOne(REGULATORY_PACK.ID),
        ) { "the seeded pack $code is missing" }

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
        /** The bootstrap tenant `V3` seeds in every database. */
        val BOOTSTRAP_TENANT: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")

        /** The business date a case plants; the binding it plants starts on the same day. */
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
