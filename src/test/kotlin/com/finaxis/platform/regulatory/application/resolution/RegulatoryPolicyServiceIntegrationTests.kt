package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.bindings.OrganisationRegulatoryBindingStore
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.PackVersionStoredParameters
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.Currency
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The policy read path against PostgreSQL (#510, ADR 0060 W3). One pack per test, in market `XJ`,
 * year 2050, regulators `R510J` plus a counter (decision P). The context's [RegulatoryPolicy] is
 * the bean; a "fresh process" is a service built here with its own cache, so a restart is modelled
 * without a restart. Tampering runs as the application role in a transaction that rolls back.
 *
 * The meters are read as deltas: the registry is the context's, shared by every class in the JVM.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPolicyServiceIntegrationTests(
    private val policy: RegulatoryPolicy,
    private val versions: RegulatoryPackVersionStore,
    private val packs: RegulatoryPackStore,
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
    private lateinit var bindingStore: OrganisationRegulatoryBindingStore

    @Autowired
    private lateinit var parameters: RegulatoryParameterStore

    @Autowired
    private lateinit var transitionLog: RegulatoryPackVersionTransitionLog

    @Autowired
    private lateinit var telemetry: RegulatoryPolicyTelemetry

    @Autowired
    private lateinit var meters: MeterRegistry

    private val dsl: DSLContext = database.ownerDsl

    private val tamper = PolicyTamper(appDsl, dsl)

    @AfterEach
    fun restoreTampered() = tamper.restore()

    private val schema = RegulatorySchemaFixture(appDsl, dsl)
    private val support by lazy {
        val tenants = TenantAdminOrganisationFixture(organisations, dsl)
        PolicyTestSupport(proposals, decisions, schema, tenants)
    }

    @Test
    fun `forPack resolves the version in force at each boundary`() {
        val pack = support.pack(MARKET, PREFIX)
        val v1 = support.approve(pack, JAN)
        val v2 = support.approve(pack, JUL)

        assertRefused(RegulatoryPolicyErrors.PACK_VERSION_MISSING) {
            policy.forPack(pack.packCode, LocalDate.of(2049, 12, 31))
        }
        assertEquals(v1.id, policy.forPack(pack.packCode, JAN).packVersionId)
        assertEquals(v1.id, policy.forPack(pack.packCode, LocalDate.of(2050, 6, 30)).packVersionId)
        assertEquals(v2.id, policy.forPack(pack.packCode, JUL).packVersionId)
        assertEquals(v2.id, policy.forPack(pack.packCode, LocalDate.of(2099, 12, 31)).packVersionId)
    }

    @Test
    fun `forPack ignores a version in preparation`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        val v2 = support.approve(pack, JUL)
        support.pending(pack, LocalDate.of(2051, 1, 1))

        assertEquals(v2.id, policy.forPack(pack.packCode, LocalDate.of(2051, 1, 1)).packVersionId)
    }

    @Test
    fun `forPack of an unknown pack is regulatory pack_not_found and is counted`() {
        val before = resolutions(ENTRY_PACK, OUTCOME_PACK_NOT_FOUND)

        assertRefused(RegulatoryPolicyErrors.PACK_NOT_FOUND) {
            policy.forPack("XJ-R510J0-NONE", JAN)
        }

        assertEquals(1.0, resolutions(ENTRY_PACK, OUTCOME_PACK_NOT_FOUND) - before)
    }

    @Test
    fun `the snapshot reads the approved values`() {
        val pack = support.pack(MARKET, PREFIX)
        val v1 = support.approve(pack, JAN)

        val snapshot = policy.forPack(pack.packCode, JAN)

        assertEquals(v1.id, snapshot.packVersionId)
        assertEquals(1, snapshot.versionNumber)
        assertEquals(Currency.getInstance("TZS"), snapshot.marketCurrency())
        assertEquals(BigDecimal("15"), snapshot.minLiquidityRatioPct())
    }

    /**
     * A cache hit returns the same snapshot, reads no parameter and counts no check. The first
     * load of each version counts exactly one verified `LOAD` check.
     */
    @Test
    fun `a second resolution of a version is served from the cache and counts no check`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        support.approve(pack, JUL)
        val store = CountingParameterStore(parameters)
        val service = freshProcess(store = store)
        val verifiedBefore = loadChecks(VERIFIED, REASON_NONE)

        val first = service.forPack(pack.packCode, FEB)
        assertEquals(1.0, loadChecks(VERIFIED, REASON_NONE) - verifiedBefore)

        val second = service.forPack(pack.packCode, FEB)
        assertSame(first, second)
        assertEquals(1, store.reads.get())
        assertEquals(1.0, loadChecks(VERIFIED, REASON_NONE) - verifiedBefore)

        service.forPack(pack.packCode, AUG)
        assertEquals(2, store.reads.get())
        assertEquals(2.0, loadChecks(VERIFIED, REASON_NONE) - verifiedBefore)
    }

    /**
     * After a restart the tampered content is refused on every call, and the mismatch is counted
     * by its reason (`approval_digest`) and by the refused resolution, not only by its code.
     */
    @Test
    fun `a fresh process verifies again, so a change is refused after a restart`() {
        val pack = support.pack(MARKET, PREFIX)
        val version = support.approve(pack, JAN)
        val warmCache = PolicySnapshotCache()
        val warm = freshProcess(cache = warmCache)
        val cached = warm.forPack(pack.packCode, FEB)
        val restartCache = PolicySnapshotCache()

        transactions.execute { status ->
            tamper.repointWithChangedCitation(
                version.id,
                pack.packCode,
                JAN,
                LICENCE_CLASS,
            )
            val mismatchBefore = loadChecks(MISMATCH, REASON_APPROVAL_DIGEST)
            val refusedBefore = resolutions(ENTRY_PACK, OUTCOME_CONTENT_MISMATCH)

            // The warm process still serves its cached snapshot: the window the daily check closes.
            assertSame(cached, warm.forPack(pack.packCode, FEB))

            // A restarted process verifies the tampered content and refuses it, on every call.
            val restarted = freshProcess(cache = restartCache)
            assertRefused(RegulatoryPolicyErrors.CONTENT_MISMATCH) {
                restarted.forPack(pack.packCode, FEB)
            }
            assertRefused(RegulatoryPolicyErrors.CONTENT_MISMATCH) {
                restarted.forPack(pack.packCode, FEB)
            }
            assertEquals(0, restartCache.size())
            assertEquals(2.0, loadChecks(MISMATCH, REASON_APPROVAL_DIGEST) - mismatchBefore)
            assertEquals(2.0, resolutions(ENTRY_PACK, OUTCOME_CONTENT_MISMATCH) - refusedBefore)
            status.setRollbackOnly()
        }
    }

    /**
     * Decision E: a retired pack still resolves, because its version's history and its bindings
     * keep it. The retirement is rolled back, so the shared pack row is never committed as retired.
     */
    @Test
    fun `a retired pack still resolves its version in force`() {
        val pack = support.pack(MARKET, PREFIX)
        val version = support.approve(pack, JAN)

        transactions.execute { status ->
            appDsl.execute(
                "UPDATE public.regulatory_pack SET status = ?, " +
                    "updated_at = pg_catalog.now(), row_version = row_version + 1 WHERE id = ?",
                RegulatoryPackStatus.RETIRED.name,
                pack.id,
            )
            assertEquals(RegulatoryPackStatus.RETIRED, packs.findById(pack.id)?.status)

            assertEquals(version.id, policy.forPack(pack.packCode, JAN).packVersionId)
            status.setRollbackOnly()
        }
    }

    @Test
    fun `the context's policy refuses a tenant with no binding`() {
        assertRefused(RegulatoryPolicyErrors.BINDING_MISSING) {
            policy.forTenant(uuidV7(), JAN)
        }
    }

    /**
     * A tenant bound through `organisation_regulatory_binding` resolves to the version in force of
     * its pack, from the binding's start (#512). The binding is written and rolled back in one
     * transaction, so no committed tenant of this test is bound.
     */
    @Test
    fun `the context's policy resolves a bound tenant through the binding table`() {
        val organisation =
            RegulatoryBindingTestSupport(appDsl, dsl).insertOrganisation(market = BOUND_MARKET)
        val pack = support.pack(BOUND_MARKET, PREFIX)
        val version = support.approve(pack, BOUND_FROM)

        transactions.execute { status ->
            val binding =
                bindingStore.insertPending(organisation, pack.id, uuidV7(), BOUND_FROM, BOUND_AT)
            assertTrue(bindingStore.activate(binding, BOUND_FROM, uuidV7(), BOUND_AT))
            assertEquals(version.id, policy.forTenant(organisation, BOUND_FROM).packVersionId)
            status.setRollbackOnly()
        }
    }

    @Test
    fun `the context's policy resolves a pack`() {
        val pack = support.pack(MARKET, PREFIX)
        val v1 = support.approve(pack, JAN)

        assertEquals(v1.id, policy.forPack(pack.packCode, JAN).packVersionId)
    }

    @Test
    fun `each resolution is counted once`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        val before = resolutions(ENTRY_PACK, OUTCOME_RESOLVED)

        policy.forPack(pack.packCode, JAN)
        policy.forPack(pack.packCode, JAN)

        assertEquals(2.0, resolutions(ENTRY_PACK, OUTCOME_RESOLVED) - before)
    }

    /** A service built as a new process would build it: its own cache, verifying on first load. */
    private fun freshProcess(
        cache: PolicySnapshotCache = PolicySnapshotCache(),
        store: RegulatoryParameterStore = parameters,
    ): RegulatoryPolicyService =
        RegulatoryPolicyService(
            bindings = FakeTenantPackBindingLookup(),
            packs = packs,
            versions = versions,
            loader =
                PolicySnapshotLoader(
                    cache = cache,
                    contentCheck =
                        PackVersionContentCheck(
                            PackVersionStoredParameters(store),
                            transitionLog,
                        ),
                    telemetry = telemetry,
                ),
            telemetry = telemetry,
        )

    /** The count of resolutions by [entry] and [outcome], read from the registry. */
    private fun resolutions(
        entry: String,
        outcome: String,
    ): Double = counted(RESOLUTIONS, "entry", entry, "outcome", outcome)

    /** The count of content checks run at load, by [outcome] and [reason]. */
    private fun loadChecks(
        outcome: String,
        reason: String,
    ): Double = counted(CHECKS, "source", SOURCE_LOAD, "outcome", outcome, "reason", reason)

    private fun counted(
        name: String,
        vararg tags: String,
    ): Double =
        meters
            .find(name)
            .tags(*tags)
            .counter()
            ?.count() ?: 0.0

    private fun assertRefused(
        code: String,
        block: () -> Unit,
    ) {
        val error = assertFailsWith<ApplicationException> { block() }
        assertEquals(code, error.code)
    }

    private companion object {
        const val MARKET = "XJ"
        const val PREFIX = "R510J"

        /** The reserved market of the bound tenant (#512; never deployed, as the plan requires). */
        const val BOUND_MARKET = "XR"

        /** The first day of the bound tenant's binding and of its pack's version. */
        val BOUND_FROM: LocalDate = LocalDate.of(2056, 1, 1)

        /** The instant the binding's writes record: the day before it starts. */
        val BOUND_AT: Instant = Instant.parse("2055-12-31T10:00:00Z")
        const val LICENCE_CLASS = "TIER3A"
        const val RESOLUTIONS = "finaxis.regulatory.policy.resolutions"
        const val CHECKS = "finaxis.regulatory.content_check.checks"
        const val ENTRY_PACK = "pack"
        const val OUTCOME_RESOLVED = "resolved"
        const val OUTCOME_PACK_NOT_FOUND = "pack_not_found"
        const val OUTCOME_CONTENT_MISMATCH = "content_mismatch"
        const val SOURCE_LOAD = "load"
        const val VERIFIED = "verified"
        const val MISMATCH = "mismatch"
        const val REASON_NONE = "none"
        const val REASON_APPROVAL_DIGEST = "approval_digest"
        val JAN: LocalDate = LocalDate.of(2050, 1, 1)
        val JUL: LocalDate = LocalDate.of(2050, 7, 1)
        val FEB: LocalDate = LocalDate.of(2050, 2, 1)
        val AUG: LocalDate = LocalDate.of(2050, 8, 1)
    }
}
