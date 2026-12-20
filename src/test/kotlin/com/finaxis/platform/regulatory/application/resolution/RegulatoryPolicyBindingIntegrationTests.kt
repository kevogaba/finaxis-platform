package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.PackVersionStoredParameters
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionTransitionLog
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The tenant read path against PostgreSQL with a fake binding (#510, ADR 0060 W3 steps 1-6). Two
 * packs in market `XL`, year 2051, regulators `R510L` plus a counter (decision P). Each test builds
 * its own fresh-process service over a [FakeTenantPackBindingLookup]; the organisations are
 * generated ids, since no tenant row is needed for a binding read.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPolicyBindingIntegrationTests(
    private val packs: RegulatoryPackStore,
    private val versions: RegulatoryPackVersionStore,
    appDsl: DSLContext,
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
    private lateinit var parameters: RegulatoryParameterStore

    @Autowired
    private lateinit var transitionLog: RegulatoryPackVersionTransitionLog

    @Autowired
    private lateinit var telemetry: RegulatoryPolicyTelemetry

    @Autowired
    private lateinit var meters: MeterRegistry

    private val dsl: DSLContext = database.ownerDsl
    private val schema = RegulatorySchemaFixture(appDsl, dsl)
    private val support by lazy {
        val tenants = TenantAdminOrganisationFixture(organisations, dsl)
        PolicyTestSupport(proposals, decisions, schema, tenants)
    }

    @Test
    fun `an organisation with no binding is regulatory binding_missing`() {
        val service = freshProcess(FakeTenantPackBindingLookup())
        val before = resolvedForTenant(OUTCOME_BINDING_MISSING)

        assertRefused(RegulatoryPolicyErrors.BINDING_MISSING) {
            service.forTenant(uuidV7(), FEB28)
        }
        assertEquals(1.0, resolvedForTenant(OUTCOME_BINDING_MISSING) - before)
    }

    @Test
    fun `a date before the binding starts is binding_missing`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        val organisation = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(organisation, pack.id, MAR1)

        assertRefused(RegulatoryPolicyErrors.BINDING_MISSING) {
            freshProcess(fake).forTenant(organisation, FEB28)
        }
    }

    @Test
    fun `a pack change takes effect on its first day`() {
        val a = support.pack(MARKET, PREFIX)
        val aV1 = support.approve(a, JAN)
        val b = support.pack(MARKET, PREFIX)
        val bV1 = support.approve(b, JAN)
        val organisation = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(organisation, a.id, MAR1, JUN30)
        fake.bind(organisation, b.id, JUL1)
        val service = freshProcess(fake)

        assertEquals(aV1.id, service.forTenant(organisation, JUN30).packVersionId)
        assertEquals(bV1.id, service.forTenant(organisation, JUL1).packVersionId)
    }

    @Test
    fun `under one binding the version follows the pack's boundary`() {
        val pack = support.pack(MARKET, PREFIX)
        val v1 = support.approve(pack, JAN)
        val v2 = support.approve(pack, SEP1)
        val organisation = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(organisation, pack.id, MAR1)
        val service = freshProcess(fake)

        assertEquals(v1.id, service.forTenant(organisation, AUG31).packVersionId)
        assertEquals(v2.id, service.forTenant(organisation, SEP1).packVersionId)
    }

    @Test
    fun `a binding with no version in force is pack_version_missing`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        val organisation = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(organisation, pack.id, DEC1_2050)
        val before = resolvedForTenant(OUTCOME_PACK_VERSION_MISSING)

        assertRefused(RegulatoryPolicyErrors.PACK_VERSION_MISSING) {
            freshProcess(fake).forTenant(organisation, LocalDate.of(2050, 12, 15))
        }
        assertEquals(1.0, resolvedForTenant(OUTCOME_PACK_VERSION_MISSING) - before)
    }

    @Test
    fun `two tenants bound to one pack share one cached snapshot`() {
        val pack = support.pack(MARKET, PREFIX)
        support.approve(pack, JAN)
        val first = uuidV7()
        val second = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(first, pack.id, MAR1)
        fake.bind(second, pack.id, MAR1)
        val service = freshProcess(fake)

        assertSame(service.forTenant(first, MAR1), service.forTenant(second, MAR1))
    }

    @Test
    fun `a changed binding is visible on the next call with no eviction`() {
        val a = support.pack(MARKET, PREFIX)
        support.approve(a, JAN)
        val b = support.pack(MARKET, PREFIX)
        val bV1 = support.approve(b, JAN)
        val organisation = uuidV7()
        val fake = FakeTenantPackBindingLookup()
        fake.bind(organisation, a.id, MAR1)
        val service = freshProcess(fake)
        service.forTenant(organisation, JUN30)

        fake.clear(organisation)
        fake.bind(organisation, b.id, MAR1)

        assertEquals(bV1.id, service.forTenant(organisation, JUN30).packVersionId)
    }

    /** A service built as a new process over [bindings], with its own empty cache. */
    private fun freshProcess(bindings: TenantPackBindingLookup): RegulatoryPolicyService =
        RegulatoryPolicyService(
            bindings = bindings,
            packs = packs,
            versions = versions,
            loader =
                PolicySnapshotLoader(
                    cache = PolicySnapshotCache(),
                    contentCheck =
                        PackVersionContentCheck(
                            PackVersionStoredParameters(parameters),
                            transitionLog,
                        ),
                    telemetry = telemetry,
                ),
            telemetry = telemetry,
        )

    private fun resolvedForTenant(outcome: String): Double =
        meters
            .find(RESOLUTIONS)
            .tags("entry", "tenant", "outcome", outcome)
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
        const val MARKET = "XL"
        const val PREFIX = "R510L"
        const val RESOLUTIONS = "finaxis.regulatory.policy.resolutions"
        const val OUTCOME_BINDING_MISSING = "binding_missing"
        const val OUTCOME_PACK_VERSION_MISSING = "pack_version_missing"
        val JAN: LocalDate = LocalDate.of(2051, 1, 1)
        val FEB28: LocalDate = LocalDate.of(2051, 2, 28)
        val MAR1: LocalDate = LocalDate.of(2051, 3, 1)
        val JUN30: LocalDate = LocalDate.of(2051, 6, 30)
        val JUL1: LocalDate = LocalDate.of(2051, 7, 1)
        val AUG31: LocalDate = LocalDate.of(2051, 8, 31)
        val SEP1: LocalDate = LocalDate.of(2051, 9, 1)
        val DEC1_2050: LocalDate = LocalDate.of(2050, 12, 1)
    }
}
