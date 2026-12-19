package com.finaxis.platform.regulatory.bindings

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.application.bindings.BindingDecisionCommand
import com.finaxis.platform.regulatory.application.bindings.RequestBindingChangeCommand
import com.finaxis.platform.regulatory.application.bindings.TenantBindingChangeService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What [TenantRegulatoryBindings.packCodeOf] shows while a binding is pending (#512, the fix for an
 * unapproved pack shown for a tenant past its draft): a tenant still in `DRAFT`, `PENDING_APPROVAL`
 * or `PROVISIONING` shows its pending pack, even with a stated business date, and an `ACTIVE` or
 * `SUSPENDED` tenant with a pending initial binding shows null until the binding is approved.
 * Market `XQ`, in the reserved years. Each call runs in its own transaction, as lifecycle and the
 * tenant detail do.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantPackCodeOfIntegrationTests(
    private val bindings: TenantRegulatoryBindings,
    private val service: TenantBindingChangeService,
    transactionManager: PlatformTransactionManager,
    organisations: OrganisationProvisioningService,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl = database.ownerDsl
    private val support = RegulatoryBindingTestSupport(dsl, ownerDsl)
    private val actors = TenantAdminOrganisationFixture(organisations, dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `an active unbound tenant shows no pack until its pending initial binding is approved`() {
        val organisation = support.insertOrganisation(market = MARKET, status = "ACTIVE")
        support.insertBusinessDate(organisation, MAR10)
        val pack = support.insertPack(MARKET)
        val requested =
            service.request(
                RequestBindingChangeCommand(
                    actor(),
                    organisation,
                    codeOf(pack),
                    effectiveFrom = null,
                ),
            )

        assertNull(bindings.packCodeOf(organisation, MAR10))
        assertNull(bindings.packCodeOf(organisation, null))

        service.approve(BindingDecisionCommand(actor(), organisation, requested.id))

        assertEquals(codeOf(pack), bindings.packCodeOf(organisation, MAR10))
    }

    @Test
    fun `a suspended tenant with a pending initial binding shows no pack until it is approved`() {
        val organisation = support.insertOrganisation(market = MARKET, status = "SUSPENDED")
        support.insertBusinessDate(organisation, MAR10)
        val pack = support.insertPack(MARKET)
        service.request(
            RequestBindingChangeCommand(actor(), organisation, codeOf(pack), effectiveFrom = null),
        )

        assertNull(bindings.packCodeOf(organisation, MAR10))
        assertNull(bindings.packCodeOf(organisation, null))
    }

    @Test
    fun `a draft with a stated business date still shows its pending pack`() {
        val draft = support.insertOrganisation(market = MARKET)
        support.insertBusinessDate(draft, MAR10)
        val pack = support.insertPack(MARKET)
        transactions.execute { bindings.proposeForDraft(draft, MARKET, codeOf(pack), actor()) }

        assertEquals(codeOf(pack), bindings.packCodeOf(draft, MAR10))
    }

    private fun actor(): UUID = actors.createPlatformOperator("pack-code-${uuidV7()}")

    /** The code of the pack [packId], read as the owner. */
    private fun codeOf(packId: UUID): String =
        checkNotNull(
            ownerDsl
                .select(REGULATORY_PACK.PACK_CODE)
                .from(REGULATORY_PACK)
                .where(REGULATORY_PACK.ID.eq(packId))
                .fetchSingle()
                .value1(),
        )

    private companion object {
        const val MARKET = "XQ"
        val MAR10: LocalDate = LocalDate.of(2055, 3, 10)
    }
}
