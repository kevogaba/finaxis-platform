package com.finaxis.platform.regulatory.application.query

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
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
 * The `@GatedRead` binding reads of the platform (#513, rows 13 and 14, decision J) against
 * PostgreSQL. Market `XV`, year 2059. Each tenant is owner-written with its own bindings, and the
 * assertions name only the ids this class wrote, since the context's database is shared.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryBindingQueryServiceIntegrationTests(
    private val queries: RegulatoryBindingQueryService,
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
    fun `list and get show the tenant's own bindings only`() {
        val admin = tenants.createPlatformOperator("binding-own-admin")
        val tenantA = bindings.insertOrganisation(market = MARKET)
        val tenantB = bindings.insertOrganisation(market = MARKET)
        val packA = bindings.insertPack(MARKET)
        val packB = bindings.insertPack(MARKET)
        val bindingA = bindings.insertBinding(tenantA, packA, ACTIVE, JAN_2059)
        val bindingB = bindings.insertBinding(tenantB, packB, ACTIVE, JAN_2059)

        val listed =
            withRequestContext { queries.list(RegulatoryActor(admin), tenantA, null, 0, 25) }
        val own = withRequestContext { queries.get(RegulatoryActor(admin), tenantA, bindingA) }

        assertEquals(listOf(bindingA), listed.items.map { it.id })
        assertTrue(listed.items.all { it.organisationId == tenantA })
        assertEquals(packA, own.packId)
        assertEquals(RegulatoryBindingStatus.ACTIVE, own.status)
        assertEquals(
            BINDING_NOT_FOUND,
            refusalCode { queries.get(RegulatoryActor(admin), tenantA, bindingB) },
        )
    }

    @Test
    fun `an unknown tenant is not found`() {
        val admin = tenants.createPlatformOperator("binding-unknown-admin")
        val unknown = uuidV7()

        assertEquals(
            TENANT_NOT_FOUND,
            refusalCode {
                queries.list(RegulatoryActor(admin), unknown, null, 0, 25)
            },
        )
        assertEquals(
            TENANT_NOT_FOUND,
            refusalCode {
                queries.get(RegulatoryActor(admin), unknown, uuidV7())
            },
        )
    }

    @Test
    fun `the platform organisation lists an empty page`() {
        val admin = tenants.createPlatformOperator("binding-platform-admin")

        val listed =
            withRequestContext {
                queries.list(RegulatoryActor(admin), PlatformOrganisation.ID, null, 0, 25)
            }

        assertTrue(listed.items.isEmpty())
    }

    @Test
    fun `a caller without the view is refused first, even for an unknown tenant`() {
        val outsider = users.bareUser("binding-outsider")
        val tenant = bindings.insertOrganisation(market = MARKET)

        assertEquals(
            VIEW,
            permissionRefusal {
                queries.list(RegulatoryActor(outsider), tenant, null, 0, 25)
            },
        )
        assertEquals(
            VIEW,
            permissionRefusal {
                queries.list(RegulatoryActor(outsider), uuidV7(), null, 0, 25)
            },
        )
        assertEquals(
            VIEW,
            permissionRefusal { queries.get(RegulatoryActor(outsider), uuidV7(), uuidV7()) },
        )
    }

    /** The permission code a refused act names; the act must be refused, not answered. */
    private fun permissionRefusal(act: () -> Any): String =
        withRequestContext { assertFailsWith<MissingPermissionException>(block = { act() }) }
            .permissionCode

    /** The stable code of an application refusal. */
    private fun refusalCode(act: () -> Any): String =
        withRequestContext { assertFailsWith<ApplicationException>(block = { act() }) }.code

    private companion object {
        /** The reserved market of every tenant and pack this class writes. */
        const val MARKET = "XV"

        const val VIEW = "regulatory_pack.view"
        const val ACTIVE = "ACTIVE"
        const val TENANT_NOT_FOUND = RegulatoryBindingErrors.BINDING_TENANT_NOT_FOUND
        const val BINDING_NOT_FOUND = RegulatoryBindingErrors.BINDING_NOT_FOUND
        val JAN_2059: LocalDate = LocalDate.of(2059, 1, 1)
    }
}
