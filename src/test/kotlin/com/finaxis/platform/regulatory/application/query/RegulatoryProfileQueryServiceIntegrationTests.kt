package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The tenant regulatory profile (#513, row 18, decision K) against PostgreSQL. The Kenyan and
 * Tanzanian tenants are provisioned through the real approval and bound to the seeded packs (W7
 * languages); the unbound and unversioned cases are owner-written in market `XV`, years 2061.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryProfileQueryServiceIntegrationTests(
    private val queries: RegulatoryProfileQueryService,
    proposals: PackVersionProposalService,
    decisions: PackVersionDecisionService,
    organisations: OrganisationProvisioningService,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val owner: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, owner)
    private val bindings = RegulatoryBindingTestSupport(dsl, owner)
    private val users = RegulatoryQueryTestSupport(owner, proposals, decisions)

    @Test
    fun `a Tanzanian tenant sees two languages`() {
        val admin = tenants.createPlatformOperator("profile-tz-admin")
        val organisation =
            tenants.createActiveOrganisation("profile-tz", admin, TenantMarket.TANZANIA)

        val profile = withRequestContext { queries.profile(RegulatoryActor(admin), organisation) }

        assertEquals(organisation, profile.organisationId)
        assertEquals(TestRegulatoryPacks.TANZANIA, profile.pack.packCode)
        assertEquals("TZ", profile.pack.marketCode)
        assertEquals(profile.pack.id, profile.version.packId)
        assertEquals(listOf("en", "sw"), profile.supportedLanguages)
        assertEquals("en", profile.defaultLanguage)
        assertTrue(profile.parameters.any { it.parameterKey == DEFAULT_LANGUAGE })
    }

    @Test
    fun `a Kenyan tenant sees one language`() {
        val admin = tenants.createPlatformOperator("profile-ke-admin")
        val organisation = tenants.createActiveOrganisation("profile-ke", admin)

        val profile = withRequestContext { queries.profile(RegulatoryActor(admin), organisation) }

        assertEquals(TestRegulatoryPacks.KENYA, profile.pack.packCode)
        assertEquals("KE", profile.pack.marketCode)
        assertEquals(listOf("en"), profile.supportedLanguages)
        assertEquals("en", profile.defaultLanguage)
    }

    @Test
    fun `an unbound tenant is a conflict, binding missing`() {
        val admin = tenants.createPlatformOperator("profile-unbound-admin")
        val organisation = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisation, JAN_2061)
        tenants.grantTenantPermissionsWithViews(organisation, admin, POLICY_VIEW)

        assertEquals(
            RegulatoryPolicyErrors.BINDING_MISSING,
            refusalCode { queries.profile(RegulatoryActor(admin), organisation) },
        )
    }

    @Test
    fun `a binding with no version in force is a conflict, pack version missing`() {
        val admin = tenants.createPlatformOperator("profile-unversioned-admin")
        val organisation = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        val pack = bindings.insertPack(MARKET)
        bindings.insertBinding(organisation, pack, "ACTIVE", JAN_2061)
        bindings.insertBusinessDate(organisation, JAN_2061)
        tenants.grantTenantPermissionsWithViews(organisation, admin, POLICY_VIEW)

        assertEquals(
            RegulatoryPolicyErrors.PACK_VERSION_MISSING,
            refusalCode { queries.profile(RegulatoryActor(admin), organisation) },
        )
    }

    @Test
    fun `the platform organisation has no profile and is refused as unbound`() {
        val operator = tenants.createPlatformOperator("profile-platform-operator")

        assertEquals(
            RegulatoryPolicyErrors.BINDING_MISSING,
            refusalCode { queries.profile(RegulatoryActor(operator), PlatformOrganisation.ID) },
        )
    }

    @Test
    fun `a caller without the code is refused by the permission for the platform organisation`() {
        val nobody = users.bareUser("profile-platform-nobody")

        val refusal =
            withRequestContext {
                assertFailsWith<MissingPermissionException>(block = {
                    queries.profile(RegulatoryActor(nobody), PlatformOrganisation.ID)
                })
            }

        assertEquals(POLICY_VIEW, refusal.permissionCode)
    }

    @Test
    fun `a member without the code is refused with the named 403`() {
        val member = tenants.createPlatformOperator("profile-member")
        val organisation = tenants.createActiveOrganisationWithMember("profile-member-org", member)

        val refusal =
            withRequestContext {
                assertFailsWith<MissingPermissionException>(block = {
                    queries.profile(RegulatoryActor(member), organisation)
                })
            }

        assertEquals(POLICY_VIEW, refusal.permissionCode)
    }

    /** The stable code of an application refusal. */
    private fun refusalCode(act: () -> Any): String =
        withRequestContext { assertFailsWith<ApplicationException>(block = { act() }) }.code

    private companion object {
        /** The reserved market of the owner-written tenants and packs. */
        const val MARKET = "XV"

        const val POLICY_VIEW = "regulatory_policy.view"
        const val DEFAULT_LANGUAGE = RegulatoryParameterCatalog.DEFAULT_LANGUAGE
        val JAN_2061: LocalDate = LocalDate.of(2061, 1, 1)
    }
}
