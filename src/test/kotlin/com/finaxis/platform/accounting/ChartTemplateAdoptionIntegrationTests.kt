package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.classification.ClassificationQueryService
import com.finaxis.platform.accounting.application.classification.ListIncompleteAccountsQuery
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionService
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.accounting.support.ChartTemplateFixture
import com.finaxis.platform.accounting.support.ChartTemplateFixture.AccountRow
import com.finaxis.platform.accounting.support.InjectedCommitFailure
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ADOPTION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A tenant adopts its pack's chart in one approval (#523, ADR 0061 D8, B8), on the real services
 * and stores. The pack is fresh, of market `XY` and the years 2085 to 2086, and requires
 * `CASH_FLOW`; templates and lines are written by the owner, as a migration would.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartTemplateAdoptionIntegrationTests(
    private val dsl: DSLContext,
    private val chart: ChartOfAccountsService,
    private val boundary: PostingTransactionBoundary,
    private val database: IsolatedPostgresDatabase,
    organisations: OrganisationProvisioningService,
    context: ApplicationContext,
) {
    private val adoptions = context.getBean(ChartTemplateAdoptionService::class.java)
    private val transactionManager = context.getBean(PlatformTransactionManager::class.java)
    private val queries = context.getBean(ClassificationQueryService::class.java)
    private val proposals = context.getBean(PackVersionProposalService::class.java)
    private val decisions = context.getBean(PackVersionDecisionService::class.java)
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs = RegulatoryQueryTestSupport(database.ownerDsl, proposals, decisions)
    private val lines = ReportingLineFixture(database.ownerDsl)
    private val templates = ChartTemplateFixture(database.ownerDsl)
    private val changes = ConfigurationChangeRows(dsl)

    @Test
    fun `an approval creates the whole chart, classified, submitted and approved`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, fullChart())
        val requested = request(tenant, templateId, "sw")
        assertEquals(ChartTemplateAdoptionStatus.PENDING_APPROVAL, requested.status)
        assertTrue(accounts(tenant).isEmpty())

        val approved = approve(tenant, requested.id)

        assertEquals(ChartTemplateAdoptionStatus.APPROVED, approved.status)
        assertEquals(fullChart().size, approved.accountCount)
        val accounts = accounts(tenant).associateBy { it.code }
        assertEquals(fullChart().map { it.code }.toSet(), accounts.keys)
        assertTrue(accounts.values.all { it.status == "ACTIVE" && it.currency == "KES" })
        assertEquals(accounts.getValue("1000").id, accounts.getValue("1010").parent)
        assertEquals(accounts.getValue("1010").id, accounts.getValue("1011").parent)
        assertEquals("Akaunti 1010", accounts.getValue("1010").name)
        assertEquals("RETAINED_EARNINGS", accounts.getValue("3000").designation)
        assertEquals("INTER_BRANCH", accounts.getValue("1900").designation)
        assertEquals("FX_ROUNDING", accounts.getValue("5900").designation)
        assertEquals("SAVINGS_DEPOSITS", accounts.getValue("2100").control)
        assertEquals(
            0,
            queries
                .incomplete(
                    ListIncompleteAccountsQuery(tenant.organisationId, tenant.maker, null),
                ).totalItems,
        )
        accounts.values.forEach { account ->
            assertEquals(
                listOf("SUBMIT" to tenant.maker, "APPROVE" to tenant.checker),
                transitions(account.id),
                account.code,
            )
        }
        assertClassifiedAndApproved(tenant, accounts.getValue("1011").id)
        assertEquals(1, audits(tenant, "chart_template.adopt"))
        assertEquals(1, audits(tenant, "chart_template.approve"))
        assertEquals(1, adoptionTransitions(tenant))
    }

    private fun assertClassifiedAndApproved(
        tenant: Tenant,
        accountId: UUID,
    ) {
        val rows = changes.forEntity(tenant.organisationId, accountId)
        val added = rows.filter { it.changeKind == "ADD" }.map { it.columnAffected }.toSet()
        assertTrue(added.containsAll(setOf("account_code", "account_name")), "$added")
        val classified = rows.single { it.columnAffected == "CASH_FLOW.CASH_FLOW" }
        assertEquals("ADD", classified.changeKind)
        assertEquals(tenant.maker, classified.actorUserId)
        val approval = rows.single { it.columnAffected == "status" && it.newText == "ACTIVE" }
        assertEquals(tenant.checker, approval.actorUserId)
        assertEquals(tenant.checker, approval.approvedBy)
    }

    @Test
    fun `the maker and the system actor cannot approve`() {
        val tenant = tenant()
        grant(tenant, tenant.maker, APPROVE)
        val requested = request(tenant, templates.template(tenant.packId, smallChart()))

        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_SELF_APPROVAL) {
            approve(tenant, requested.id, tenant.maker)
        }
        assertEquals(1, denials(tenant, "chart_template.approve", tenant.maker))
        refused(PostingErrorCodes.SYSTEM_ACTOR_REFUSED) {
            approve(tenant, requested.id, SystemActor.ID)
        }
        assertTrue(accounts(tenant).isEmpty())
    }

    @Test
    fun `each act needs its own permission`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, smallChart())
        val adopter = packs.bareUser("template-adopter")
        grant(tenant, adopter, ADOPT)

        missing(ADOPT) { request(tenant, templateId, actor = tenant.checker) }
        val requested = request(tenant, templateId)
        missing(APPROVE) { approve(tenant, requested.id, adopter) }
        missing(APPROVE) { reject(tenant, requested.id, "No.", adopter) }
        missing(ADOPT) { withdraw(tenant, requested.id, tenant.checker) }
        assertTrue(accounts(tenant).isEmpty())
    }

    @Test
    fun `an approval below serializable isolation is refused`() {
        val tenant = tenant()
        val requested = request(tenant, templates.template(tenant.packId, smallChart()))

        refused(PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE) {
            withRequestContext {
                TransactionTemplate(transactionManager).execute {
                    adoptions.approve(tenant.organisationId, tenant.checker, requested.id)
                }
            }
        }
        assertTrue(accounts(tenant).isEmpty())
    }

    @Test
    fun `a template account name the API would refuse stops the request`() {
        val tenant = tenant()
        val longest = "a".repeat(MAXIMUM_NAME)
        listOf(""" ""  """, """ "  " """, "null", """ "${longest}a" """).forEach { name ->
            val rows = listOf(AccountRow("1010", names = """{"en":$name}"""))
            val templateId = templates.template(tenant.packId, rows)

            val failure =
                assertFailsWith<IllegalStateException>(name) { request(tenant, templateId) }
            assertTrue("does not parse" in failure.message.orEmpty(), failure.message)
        }
        val allowed = listOf(AccountRow("1010", names = """{"en":"$longest"}"""))
        request(tenant, templates.template(tenant.packId, allowed))
    }

    @Test
    fun `a chart that already started is refused at request and at approval`() {
        val started = tenant()
        grant(started, started.maker, CREATE)
        val templateId = templates.template(started.packId, smallChart())
        createByHand(started, "9999")
        refused(PostingErrorCodes.CHART_NOT_EMPTY) { request(started, templateId) }

        val later = tenant()
        grant(later, later.maker, CREATE)
        val requested = request(later, templates.template(later.packId, smallChart()))
        createByHand(later, "9999")
        refused(PostingErrorCodes.CHART_NOT_EMPTY) { approve(later, requested.id) }
        assertEquals(1, accounts(later).size)
    }

    @Test
    fun `a template must be of the pack, active, effective and in the language`() {
        val tenant = tenant()
        val other = tenant()

        refused(PostingErrorCodes.CHART_TEMPLATE_NOT_FOUND) {
            request(tenant, UUID.randomUUID())
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_NOT_IN_PACK) {
            request(tenant, templates.template(other.packId, smallChart()))
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_NOT_ACTIVE) {
            request(tenant, templates.template(tenant.packId, smallChart(), "RETIRED"))
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_NOT_ACTIVE) {
            request(
                tenant,
                templates.template(
                    tenant.packId,
                    smallChart(),
                    effectiveFrom = BUSINESS_DATE.plusDays(1),
                ),
            )
        }
        val english = listOf(AccountRow("1010", names = """{"en":"Cash"}"""))
        refused(PostingErrorCodes.CHART_TEMPLATE_LANGUAGE_UNAVAILABLE) {
            request(tenant, templates.template(tenant.packId, english), "sw")
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_LANGUAGE_UNAVAILABLE) {
            request(tenant, templates.template(tenant.packId, smallChart()), "fr")
        }
        val unbound = tenant(bound = false)
        refused(PostingErrorCodes.CLASSIFICATION_PACK_MISSING) {
            request(unbound, templates.template(tenant.packId, smallChart()))
        }
    }

    @Test
    fun `one request is open at a time, and a rejected or withdrawn one frees the tenant`() {
        val tenant = tenant()
        val templateId = templates.template(tenant.packId, smallChart())
        // Before the first act: the effective permissions are cached from then on.
        grant(tenant, tenant.maker, APPROVE)
        grant(tenant, tenant.checker, ADOPT)
        val first = request(tenant, templateId)
        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_EXISTS) {
            request(tenant, templateId)
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_REASON_REQUIRED) {
            reject(tenant, first.id, " ")
        }
        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_SELF_APPROVAL) {
            reject(tenant, first.id, "No.", tenant.maker)
        }
        assertEquals(
            ChartTemplateAdoptionStatus.REJECTED,
            reject(tenant, first.id, "No.").status,
        )
        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_PENDING) {
            approve(tenant, first.id)
        }
        val second = request(tenant, templateId)
        refused(PostingErrorCodes.CHART_TEMPLATE_ADOPTION_NOT_THE_MAKER) {
            withdraw(tenant, second.id, tenant.checker)
        }
        assertEquals(1, denials(tenant, "chart_template.reject", tenant.maker))
        assertEquals(1, denials(tenant, "chart_template.reject", tenant.checker))
        assertEquals(1, denials(tenant, "chart_template.withdraw", tenant.checker))
        assertEquals(ChartTemplateAdoptionStatus.WITHDRAWN, withdraw(tenant, second.id).status)
        assertEquals(
            ChartTemplateAdoptionStatus.APPROVED,
            approve(tenant, request(tenant, templateId).id).status,
        )
    }

    @Test
    fun `a missing line or classification refuses the approval and leaves nothing`() {
        val tenant = tenant()
        val missing =
            listOf(AccountRow("1010", classifications = cashFlow("NO_SUCH_LINE")))
        val first = request(tenant, templates.template(tenant.packId, missing))
        refused(PostingErrorCodes.CHART_TEMPLATE_LINE_MISSING) { approve(tenant, first.id) }
        withdraw(tenant, first.id)

        val unclassified =
            listOf(
                AccountRow("1010", classifications = cashFlow()),
                AccountRow("1020", sortOrder = 1),
            )
        val second = request(tenant, templates.template(tenant.packId, unclassified))
        val before = footprint(tenant)

        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) { approve(tenant, second.id) }

        assertEquals(before, footprint(tenant))
        assertTrue(accounts(tenant).isEmpty())
    }

    @Test
    fun `an approval whose commit fails leaves nothing`() {
        val tenant = tenant()
        val requested = request(tenant, templates.template(tenant.packId, smallChart()))
        val before = footprint(tenant)

        val failure =
            InjectedCommitFailure
                .install(
                    owner = database.ownerDataSource,
                    table = "audit_event",
                    whenSql =
                        "NEW.action = 'chart_template.approve' AND " +
                            "NEW.organisation_id = '${tenant.organisationId}'",
                ).use { runCatching { approve(tenant, requested.id) }.exceptionOrNull() }

        assertTrue(
            generateSequence(failure) { it.cause }
                .any { it.message?.contains(InjectedCommitFailure.MARKER) == true },
            "$failure",
        )
        assertEquals(before, footprint(tenant))
        approve(tenant, requested.id)
        assertEquals(smallChart().size, accounts(tenant).size)
    }

    @Test
    fun `five hundred accounts are adopted and five hundred and one are refused`() {
        val tooLarge = tenant()
        refused(PostingErrorCodes.CHART_TEMPLATE_TOO_LARGE) {
            request(tooLarge, templates.template(tooLarge.packId, many(MAXIMUM + 1)))
        }
        val tenant = tenant()
        val requested = request(tenant, templates.template(tenant.packId, deep()))

        val started = System.nanoTime()
        val approved = approve(tenant, requested.id)
        val seconds = (System.nanoTime() - started) / NANOS_PER_SECOND

        println("500-account adoption approval took $seconds s")
        assertEquals(MAXIMUM, approved.accountCount)
        assertTrue(seconds < MAXIMUM_SECONDS, "$seconds s")
    }

    /** Four levels: 5, 20 and 75 headers over 400 postable accounts. */
    private fun deep(): List<AccountRow> {
        val top = (1..5).map { AccountRow("A$it", usage = "HEADER") }
        val second = children("B", SECOND_LEVEL, top)
        val third = children("C", THIRD_LEVEL, second)
        val leaves =
            (1..MAXIMUM - top.size - second.size - third.size).map {
                AccountRow(
                    "D$it",
                    parent = third[it % third.size].code,
                    classifications = cashFlow(),
                )
            }
        return top + second + third + leaves
    }

    private fun children(
        prefix: String,
        count: Int,
        parents: List<AccountRow>,
    ) = (1..count).map {
        AccountRow("$prefix$it", parent = parents[it % parents.size].code, usage = "HEADER")
    }

    private fun many(count: Int): List<AccountRow> =
        (1..count).map { AccountRow(it.toString().padStart(5, '0'), classifications = cashFlow()) }

    private fun smallChart(): List<AccountRow> =
        listOf(
            AccountRow("1000", usage = "HEADER"),
            AccountRow("1010", parent = "1000", classifications = cashFlow()),
        )

    private fun fullChart(): List<AccountRow> =
        listOf(
            AccountRow("1000", usage = "HEADER", sortOrder = 1),
            AccountRow(
                "1011",
                parent = "1010",
                classifications = cashFlow(),
                sortOrder = 1,
            ),
            AccountRow("1010", parent = "1000", usage = "HEADER", sortOrder = 1),
            AccountRow(
                "1900",
                parent = "1000",
                manual = false,
                monetary = false,
                designation = "INTER_BRANCH",
                classifications = cashFlow(),
                sortOrder = 2,
            ),
            AccountRow(
                "2100",
                accountClass = "LIABILITY",
                manual = false,
                control = "SAVINGS_DEPOSITS",
                classifications = cashFlow(),
                sortOrder = 2,
            ),
            AccountRow(
                "3000",
                accountClass = "EQUITY",
                monetary = false,
                designation = "RETAINED_EARNINGS",
                classifications = cashFlow(),
                sortOrder = 3,
            ),
            AccountRow(
                "5900",
                accountClass = "EXPENSE",
                monetary = false,
                designation = "FX_ROUNDING",
                sortOrder = 4,
            ),
        )

    private fun cashFlow(line: String = "LINE_1") = """{"CASH_FLOW":{"CASH_FLOW":"$line"}}"""

    private fun tenant(bound: Boolean = true): Tenant {
        val pack = packs.freshPack(MARKET)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == SCHEMES_KEY } +
                ProposedParameter(SCHEMES_KEY, null, """["CASH_FLOW"]""", CITATION)
        packs.approved(
            tenants.createPlatformOperator("template-maker"),
            tenants.createPlatformOperator("template-checker"),
            pack,
            FROM,
            parameters,
        )
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        if (bound) {
            bindings.insertBinding(organisationId, pack.id, "ACTIVE", effectiveFrom = FROM)
        }
        // The seeded split: one code each, and neither gl_account.create nor .approve (R2).
        val maker = packs.bareUser("template-actor")
        val checker = packs.bareUser("template-second")
        tenants.grantTenantPermissionsWithViews(organisationId, maker, ADOPT)
        tenants.grantTenantPermissionsWithViews(organisationId, checker, APPROVE)
        lines.line(LineRow(pack.id))
        return Tenant(organisationId, maker, checker, pack.id)
    }

    private fun request(
        tenant: Tenant,
        templateId: UUID,
        language: String = "en",
        actor: UUID = tenant.maker,
    ): ChartTemplateAdoption =
        withRequestContext {
            adoptions.request(tenant.organisationId, actor, templateId, language)
        }

    private fun grant(
        tenant: Tenant,
        actor: UUID,
        code: String,
    ) = tenants.grantTenantPermissionsWithViews(tenant.organisationId, actor, code)

    private fun missing(
        code: String,
        block: () -> Unit,
    ) {
        val refusal = assertFailsWith<MissingPermissionException> { block() }
        assertEquals(code, refusal.permissionCode)
    }

    private fun denials(
        tenant: Tenant,
        action: String,
        actor: UUID,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(tenant.organisationId)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.ACTOR_USER_ID.eq(actor))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
        )

    private fun approve(
        tenant: Tenant,
        adoptionId: UUID,
        actor: UUID = tenant.checker,
    ): ChartTemplateAdoption =
        withRequestContext {
            boundary.execute("chart template approval") {
                adoptions.approve(tenant.organisationId, actor, adoptionId)
            }
        }

    private fun reject(
        tenant: Tenant,
        adoptionId: UUID,
        reason: String,
        actor: UUID = tenant.checker,
    ): ChartTemplateAdoption =
        withRequestContext {
            adoptions.reject(tenant.organisationId, actor, adoptionId, reason)
        }

    private fun withdraw(
        tenant: Tenant,
        adoptionId: UUID,
        actor: UUID = tenant.maker,
    ): ChartTemplateAdoption =
        withRequestContext { adoptions.withdraw(tenant.organisationId, actor, adoptionId) }

    private fun createByHand(
        tenant: Tenant,
        code: String,
    ) = withRequestContext {
        chart.create(
            CreateGlAccountCommand(
                organisationId = tenant.organisationId,
                actorId = tenant.maker,
                code = AccountCode(code),
                name = "By hand",
                accountClass = AccountClass.ASSET,
                usage = AccountUsage.POSTABLE,
            ),
        )
    }

    private fun accounts(tenant: Tenant): List<Row> =
        dsl
            .selectFrom(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(tenant.organisationId))
            .fetch()
            .map {
                Row(
                    it.id!!,
                    it.accountCode!!,
                    it.accountName!!,
                    it.status!!,
                    it.currencyCode!!,
                    it.parentAccountId,
                    it.designation,
                    it.controlSubledgerKind,
                )
            }

    private fun transitions(accountId: UUID): List<Pair<String, UUID>> =
        dsl
            .selectFrom(GL_ACCOUNT_TRANSITION_LOG)
            .where(GL_ACCOUNT_TRANSITION_LOG.ENTITY_ID.eq(accountId))
            .orderBy(GL_ACCOUNT_TRANSITION_LOG.CREATED_AT, GL_ACCOUNT_TRANSITION_LOG.ID)
            .fetch()
            .map { it.transitionName!! to it.createdBy!! }

    private fun adoptionTransitions(tenant: Tenant): Int =
        dsl.fetchCount(
            CHART_TEMPLATE_ADOPTION_TRANSITION_LOG,
            CHART_TEMPLATE_ADOPTION_TRANSITION_LOG.ORGANISATION_ID.eq(tenant.organisationId),
        )

    private fun audits(
        tenant: Tenant,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(tenant.organisationId)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
        )

    /** Every durable effect of an approval: accounts, logs, change and success audit rows. */
    private fun footprint(tenant: Tenant): List<Int> {
        val organisationId = tenant.organisationId
        return listOf(
            dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.ORGANISATION_ID.eq(organisationId)),
            dsl.fetchCount(
                GL_ACCOUNT_TRANSITION_LOG,
                GL_ACCOUNT_TRANSITION_LOG.ORGANISATION_ID.eq(organisationId),
            ),
            adoptionTransitions(tenant),
            dsl.fetchCount(
                CONFIGURATION_CHANGE,
                CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisationId),
            ),
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
            ),
        )
    }

    private fun refused(
        code: String,
        block: () -> Unit,
    ) {
        val refusal = assertFailsWith<ApplicationException> { block() }
        assertEquals(code, refusal.code)
    }

    private class Tenant(
        val organisationId: UUID,
        val maker: UUID,
        val checker: UUID,
        val packId: UUID,
    )

    private data class Row(
        val id: UUID,
        val code: String,
        val name: String,
        val status: String,
        val currency: String,
        val parent: UUID?,
        val designation: String?,
        val control: String?,
    )

    private companion object {
        const val MARKET = "XY"
        const val CITATION = "ADR 0061 A5"
        const val SCHEMES_KEY = "required_classification_schemes"
        const val MAXIMUM = 500
        const val SECOND_LEVEL = 20
        const val THIRD_LEVEL = 75
        const val MAXIMUM_SECONDS = 30
        const val MAXIMUM_NAME = 200
        const val ADOPT = "chart_template.adopt"
        const val APPROVE = "chart_template.approve"
        const val CREATE = "gl_account.create"
        const val NANOS_PER_SECOND = 1_000_000_000.0
        val FROM: LocalDate = LocalDate.of(2085, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2085, 6, 1)
    }
}
