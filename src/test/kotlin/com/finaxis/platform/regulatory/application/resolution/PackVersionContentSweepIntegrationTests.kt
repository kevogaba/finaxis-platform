package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.config.RegulatoryContentCheckProperties
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The daily content sweep against PostgreSQL (#510, ADR 0060 Q1, decision K). Market `XN`, year
 * 2052, regulators `R510N` plus a counter (decision P).
 *
 * The approvals are committed, as the other policy tests commit theirs. Each tampering, and each
 * sweep that must see it, runs in one [TransactionTemplate] block that is rolled back, so no
 * tampered row is committed and the sweep's per-version transactions join the block. The shared
 * database holds other classes' planted fake-digest approvals, so every sweep assertion is narrowed
 * to this test's own version ids. The sweep evicts from the context's [PolicySnapshotCache], the
 * bean the context's policy loads through, so these tests read that same bean.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionContentSweepIntegrationTests(
    private val sweep: PackVersionContentSweep,
    private val policy: RegulatoryPolicy,
    private val cache: PolicySnapshotCache,
    private val appDsl: DSLContext,
    private val transactions: TransactionTemplate,
    database: IsolatedPostgresDatabase,
) {
    // Field-injected to keep the constructor within detekt's six parameters (test precedent).
    @Autowired
    private lateinit var proposals: PackVersionProposalService

    @Autowired
    private lateinit var decisions: PackVersionDecisionService

    @Autowired
    private lateinit var organisations: OrganisationProvisioningService

    @Autowired
    private lateinit var packs: RegulatoryPackStore

    @Autowired
    private lateinit var versions: RegulatoryPackVersionInForceReads

    @Autowired
    private lateinit var stored: RegulatoryPackVersionStore

    @Autowired
    private lateinit var contentCheck: PackVersionContentCheck

    @Autowired
    private lateinit var telemetry: RegulatoryPolicyTelemetry

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var properties: RegulatoryContentCheckProperties

    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var meters: MeterRegistry

    private val dsl: DSLContext = database.ownerDsl

    private val tamper = PolicyTamper(appDsl, dsl)

    @AfterEach
    fun restoreTampered() = tamper.restore()

    private val schema by lazy { RegulatorySchemaFixture(appDsl, dsl) }
    private val support by lazy {
        val tenants = TenantAdminOrganisationFixture(organisations, dsl)
        PolicyTestSupport(proposals, decisions, schema, tenants)
    }

    @Test
    fun `the sweep verifies an untampered version and reports a tampered one by id`() {
        val verified = support.approve(support.pack(MARKET, PREFIX), JAN)
        val tamperedPack = support.pack(MARKET, PREFIX)
        val tampered = support.approve(tamperedPack, JAN)

        val result =
            rolledBack {
                tamper.repointWithChangedCitation(
                    tampered.id,
                    tamperedPack.packCode,
                    JAN,
                    LICENCE_CLASS,
                )
                sweep.run()
            }

        assertTrue(tampered.id in result.mismatched)
        assertFalse(verified.id in result.mismatched)
        assertTrue(result.checked >= 2)
    }

    @Test
    fun `the sweep evicts a tampered version's cached snapshot and keeps an untouched one`() {
        val tamperedPack = support.pack(MARKET, PREFIX)
        val tampered = support.approve(tamperedPack, JAN)
        val otherPack = support.pack(MARKET, PREFIX)
        val other = support.approve(otherPack, JAN)
        policy.forPack(tamperedPack.packCode, FEB)
        policy.forPack(otherPack.packCode, FEB)
        val cachedTampered = cache.get(tampered.id)
        val cachedOther = cache.get(other.id)
        assertNotNull(cachedTampered)
        assertNotNull(cachedOther)

        rolledBack {
            tamper.repointWithChangedCitation(
                tampered.id,
                tamperedPack.packCode,
                JAN,
                LICENCE_CLASS,
            )
            sweep.run()
            assertNull(cache.get(tampered.id))
            assertSame(cachedOther, cache.get(other.id))
        }
    }

    @Test
    fun `the sweep checks superseded versions too`() {
        val pack = support.pack(MARKET, PREFIX)
        val first = support.approve(pack, JAN)
        support.approve(pack, JUL)
        assertEquals(RegulatoryPackVersionStatus.SUPERSEDED, stored.findById(first.id)?.status)

        val result =
            rolledBack {
                schema.insertLogRow(first.id, RegulatoryPackVersionTransition.APPROVE.name)
                sweep.run()
            }

        assertTrue(first.id in result.mismatched)
    }

    /**
     * After a run, the gauges hold that run's mismatch count and its time, so an alert on either
     * sees the sweep. Deleting the sweep's publish call leaves the gauges unregistered, and the
     * lookups below then fail.
     */
    @Test
    fun `a sweep publishes its mismatch count and the time it ran to the gauges`() {
        val tamperedPack = support.pack(MARKET, PREFIX)
        val tampered = support.approve(tamperedPack, JAN)
        val runStartedAt = Instant.now().epochSecond

        val result =
            rolledBack {
                tamper.repointWithChangedCitation(
                    tampered.id,
                    tamperedPack.packCode,
                    JAN,
                    LICENCE_CLASS,
                )
                sweep.run()
            }

        assertTrue(tampered.id in result.mismatched)
        assertEquals(result.mismatched.size.toDouble(), gauge(MISMATCHED_VERSIONS))
        assertTrue(gauge(LAST_RUN_EPOCH_SECONDS) >= runStartedAt.toDouble())
    }

    @Test
    fun `a check that throws is counted failed with its class name, and the sweep goes on`() {
        support.approve(support.pack(MARKET, PREFIX), JAN)
        support.approve(support.pack(MARKET, PREFIX), JAN)
        val failingPacks =
            object : RegulatoryPackStore by packs {
                override fun findById(packId: UUID): RegulatoryPack? = error("planted failure")
            }
        val failing =
            PackVersionContentSweep(
                versions = versions,
                packs = failingPacks,
                contentCheck = contentCheck,
                cache = cache,
                telemetry = telemetry,
                support = ContentSweepSupport(properties, transactionManager),
            )

        val errorsBefore = sweepChecks(OUTCOME_ERROR)
        val result = failing.run()

        assertTrue(result.checked >= 2)
        assertEquals(result.failed.toDouble(), sweepChecks(OUTCOME_ERROR) - errorsBefore)
        assertEquals(result.checked, result.failed)
        assertEquals(0, result.verified)
        assertEquals(emptyList(), result.mismatched)
        assertEquals("java.lang.IllegalStateException", result.failureClass)
    }

    /**
     * Each check is counted once by its source and outcome: the sweep's verified and mismatch
     * counts equal what it returns.
     */
    @Test
    fun `the sweep counts each check by source and outcome`() {
        val tamperedPack = support.pack(MARKET, PREFIX)
        val tampered = support.approve(tamperedPack, JAN)
        support.approve(support.pack(MARKET, PREFIX), JAN)
        val verifiedBefore = sweepChecks(OUTCOME_VERIFIED)
        val mismatchBefore = sweepChecks(OUTCOME_MISMATCH)

        val result =
            rolledBack {
                tamper.repointWithChangedCitation(
                    tampered.id,
                    tamperedPack.packCode,
                    JAN,
                    LICENCE_CLASS,
                )
                sweep.run()
            }

        assertEquals(result.verified.toDouble(), sweepChecks(OUTCOME_VERIFIED) - verifiedBefore)
        assertEquals(
            result.mismatched.size.toDouble(),
            sweepChecks(OUTCOME_MISMATCH) - mismatchBefore,
        )
    }

    /**
     * A disabled sweep publishes nothing. It gets its own registry and clock, so a publish on the
     * disabled path registers the gauges there and fails the null checks. The context's shared
     * gauges cannot show it: their time has one-second resolution, and back-to-back runs hide it.
     */
    @Test
    fun `a disabled sweep reads nothing and registers no sweep gauge`() {
        val registry = SimpleMeterRegistry()
        val disabled =
            PackVersionContentSweep(
                versions = UnreadableVersions,
                packs = packs,
                contentCheck = contentCheck,
                cache = cache,
                telemetry = RegulatoryPolicyTelemetry(registry, FIXED_CLOCK),
                support =
                    ContentSweepSupport(
                        RegulatoryContentCheckProperties(enabled = false),
                        transactionManager,
                    ),
            )

        assertEquals(ContentSweepResult.DISABLED, disabled.run())
        assertNull(registry.find(MISMATCHED_VERSIONS).gauge())
        assertNull(registry.find(LAST_RUN_EPOCH_SECONDS).gauge())
    }

    @Test
    fun `the defaults bind from application yaml`() {
        assertTrue(properties.enabled)
        assertEquals("0 45 2 * * *", environment.getProperty(SCHEDULE_PROPERTY))
    }

    /** A version reader that must never be called: the disabled sweep reads nothing. */
    private object UnreadableVersions : RegulatoryPackVersionInForceReads {
        override fun findInForce(
            packId: UUID,
            date: LocalDate,
        ): RegulatoryPackVersion = error("A disabled sweep reads no version.")

        override fun listInForce(
            afterId: UUID?,
            limit: Int,
        ): List<RegulatoryPackVersion> = error("A disabled sweep reads no version.")

        override fun findLatestApproved(packId: UUID): RegulatoryPackVersion =
            error("A disabled sweep reads no version.")
    }

    /**
     * Runs [block] in a transaction that is always rolled back, and returns its value. The sweep's
     * per-version transactions join it, so they see the block's tampering.
     */
    private fun <T : Any> rolledBack(block: () -> T): T =
        checkNotNull(
            transactions.execute { status ->
                block().also { status.setRollbackOnly() }
            },
        )

    /** The sum of the sweep's content checks with [outcome], over every reason. */
    private fun sweepChecks(outcome: String): Double =
        meters
            .find(CHECKS)
            .tags("source", SOURCE_SWEEP, "outcome", outcome)
            .counters()
            .sumOf { it.count() }

    /** The value of the gauge [name], which the sweep registers on its first run. */
    private fun gauge(name: String): Double = meters.get(name).gauge().value()

    private companion object {
        const val MARKET = "XN"
        const val PREFIX = "R510N"
        const val LICENCE_CLASS = "TIER3A"
        const val CHECKS = "finaxis.regulatory.content_check.checks"
        const val MISMATCHED_VERSIONS = "finaxis.regulatory.content_check.mismatched_versions"
        const val LAST_RUN_EPOCH_SECONDS = "finaxis.regulatory.content_check.last_run_epoch_seconds"
        const val SOURCE_SWEEP = "sweep"
        const val OUTCOME_VERIFIED = "verified"
        const val OUTCOME_MISMATCH = "mismatch"
        const val OUTCOME_ERROR = "error"
        const val SCHEDULE_PROPERTY = "finaxis.regulatory.content-check.schedule"
        val JAN: LocalDate = LocalDate.of(2052, 1, 1)
        val JUL: LocalDate = LocalDate.of(2052, 7, 1)
        val FEB: LocalDate = LocalDate.of(2052, 2, 1)
        val FIXED_CLOCK: Clock = Clock.fixed(Instant.parse("2052-06-01T02:45:00Z"), ZoneOffset.UTC)
    }
}
