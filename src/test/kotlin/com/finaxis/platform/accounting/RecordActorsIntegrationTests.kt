package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.adapter.outbound.persistence.JooqRecordActorLookup
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.RecordActorQueryService
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.jooq.ExecuteContext
import org.jooq.ExecuteListener
import org.jooq.impl.DefaultExecuteListenerProvider
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Who is behind a GL account and a manual journal, read from the row and its transition log. The
 * posted journal's people are read over HTTP in [JournalApiIntegrationTests].
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RecordActorsIntegrationTests(
    private val dsl: DSLContext,
    private val manual: ManualJournalService,
    private val chart: ChartOfAccountsService,
    private val lifecycle: GlAccountLifecycleService,
    private val service: RecordActorQueryService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val lookup = JooqRecordActorLookup(dsl)
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)

    @Test
    fun `an account names its creator, its submitter and, once approved, its approver`() {
        val tenant = tenant("actors-gl")
        val id = createAccount(tenant)
        assertEquals(People("Maker", null, null), people(glAccounts(tenant, id)))

        act(tenant, tenant.maker, id) { lifecycle.submit(it) }
        act(tenant, tenant.checker, id) { lifecycle.reject(it) }
        act(tenant, tenant.maker, id) { lifecycle.submit(it) }
        assertEquals(
            People("Maker", "Maker", null),
            people(glAccounts(tenant, id)),
            "returned and submitted again: submitted, not approved",
        )

        act(tenant, tenant.checker, id) { lifecycle.approve(it) }
        assertEquals(People("Maker", "Maker", "Checker"), people(glAccounts(tenant, id)))
    }

    @Test
    fun `a manual journal names its latest submitter`() {
        val tenant = tenant("actors-mj")
        val id = fx.create(tenant, tenant.maker, "10.00").id
        fx.submit(tenant, tenant.maker, id)
        fx.inContext(tenant, tenant.checker) {
            manual.reject(
                ManualJournalTransitionCommand(fx.context(tenant, tenant.checker), id, "Again"),
            )
        }
        val heir = fx.newAdministrator(tenant, "actors-mj-heir")
        name(heir, "Heir")
        dsl
            .update(MANUAL_JOURNAL)
            .set(MANUAL_JOURNAL.CREATED_BY, heir)
            .where(MANUAL_JOURNAL.ID.eq(id))
            .execute()
        fx.submit(tenant, heir, id)

        val journals = lookup.ofManualJournals(tenant.organisationId, listOf(id))
        assertEquals(People("Heir", "Heir", null), people(journals.getValue(id)))
    }

    @Test
    fun `someone outside the tenant, and a row nobody is recorded on, are not named`() {
        val tenant = tenant("actors-outside")
        val outsider = createAccount(tenant, "1500")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.CREATED_BY, fx.newUser("actors-platform"))
            .where(GL_ACCOUNT.ID.eq(outsider))
            .execute()

        assertNull(glAccounts(tenant, outsider).createdBy)
        assertEquals(RecordActors(null, null, null), glAccounts(tenant, tenant.cashAccountId))
    }

    @Test
    fun `the people a record names by id are named, unless they are outside the tenant`() {
        val tenant = tenant("actors-named")
        val outsider = fx.newUser("actors-named-platform")
        val ids = listOf(tenant.maker, null, outsider, tenant.checker, tenant.maker)

        val named =
            service.named(
                tenant.organisationId,
                tenant.checker,
                AccountingPermissions.JOURNAL_VIEW,
                ids,
            )

        assertEquals(
            mapOf(tenant.maker to "Maker", tenant.checker to "Checker"),
            named.mapValues { it.value.displayName },
        )
    }

    @Test
    fun `a journal that came from no manual journal has nobody who prepared it`() {
        val tenant = schema.createTenant("actors-direct")
        val journal = schema.insertBalancedJournal(tenant)

        assertEquals(
            mapOf(journal to JournalActors(null, null, null)),
            lookup.ofJournals(tenant.organisationId, listOf(journal)),
        )
    }

    @Test
    fun `another tenant's records are absent, and so is an empty page`() {
        val mine = tenant("actors-mine")
        val theirs = tenant("actors-theirs")
        val account = createAccount(theirs)
        val journal = fx.create(theirs, theirs.maker, "10.00").id
        val posted = schema.insertBalancedJournal(schema.createTenant("actors-posted"))
        val here = mine.organisationId

        assertEquals(emptyMap(), lookup.ofGlAccounts(here, listOf(account)))
        assertEquals(emptyMap(), lookup.ofManualJournals(here, listOf(journal)))
        assertEquals(emptyMap(), lookup.ofJournals(here, listOf(posted)))
        assertEquals(emptyMap(), lookup.ofJournals(here, emptyList()))
    }

    @Test
    fun `a page costs the same reads whatever its size`() {
        val tenant = tenant("actors-cost")
        val ids = (1500..1519).map { createAccount(tenant, it.toString()) }
        val statements = AtomicInteger()
        val counted =
            JooqRecordActorLookup(
                dsl
                    .configuration()
                    .derive(DefaultExecuteListenerProvider(Counting(statements)))
                    .dsl(),
            )

        fun cost(page: List<UUID>): Int {
            statements.set(0)
            assertEquals(page.toSet(), counted.ofGlAccounts(tenant.organisationId, page).keys)
            return statements.get()
        }

        assertEquals(cost(ids.take(2)), cost(ids))
    }

    @Test
    fun `each read needs the view of its own record`() {
        val tenant = tenant("actors-gate")
        val reader = fx.newUser("actors-gate-reader")
        tenants.grantTenantPermissionsExactly(
            tenant.organisationId,
            reader,
            AccountingPermissions.JOURNAL_VIEW,
        )

        assertEquals(
            emptyMap(),
            service.ofManualJournals(tenant.organisationId, reader, listOf(uuidV7())),
        )
        assertFailsWith<MissingPermissionException> {
            service.ofGlAccounts(tenant.organisationId, reader, listOf(tenant.cashAccountId))
        }
        assertFailsWith<MissingPermissionException> {
            service.named(
                tenant.organisationId,
                reader,
                AccountingPermissions.OPENING_BALANCE_VIEW,
                listOf(tenant.maker),
            )
        }
    }

    private fun tenant(label: String): ManualJournalFixture.Tenant {
        val tenant = fx.provisionTenant(label, fx.newUser(label))
        name(tenant.maker, "Maker")
        name(tenant.checker, "Checker")
        return tenant
    }

    private fun name(
        userId: UUID,
        displayName: String,
    ) {
        dsl
            .update(USER_ACCOUNT)
            .set(USER_ACCOUNT.DISPLAY_NAME, displayName)
            .where(USER_ACCOUNT.ID.eq(userId))
            .execute()
    }

    private fun createAccount(
        tenant: ManualJournalFixture.Tenant,
        code: String = "1500",
    ): UUID =
        fx
            .inContext(tenant, tenant.maker) {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.maker,
                        code = AccountCode(code),
                        name = "Account $code",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.POSTABLE,
                    ),
                )
            }.id

    private fun act(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        id: UUID,
        transition: (GlAccountTransitionCommand) -> Unit,
    ) = fx.inContext(tenant, actor) {
        transition(GlAccountTransitionCommand(tenant.organisationId, id, actor, "Reviewed"))
    }

    private fun glAccounts(
        tenant: ManualJournalFixture.Tenant,
        id: UUID,
    ): RecordActors = lookup.ofGlAccounts(tenant.organisationId, listOf(id)).getValue(id)

    private fun people(actors: RecordActors) =
        People(
            actors.createdBy?.displayName,
            actors.submittedBy?.displayName,
            actors.approvedBy?.displayName,
        )

    private data class People(
        val created: String?,
        val submitted: String?,
        val approved: String?,
    )

    private class Counting(
        private val statements: AtomicInteger,
    ) : ExecuteListener {
        override fun executeStart(ctx: ExecuteContext) {
            statements.incrementAndGet()
        }
    }
}
