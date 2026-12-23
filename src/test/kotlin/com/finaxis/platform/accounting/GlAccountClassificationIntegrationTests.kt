package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.classification.ClassificationQueryService
import com.finaxis.platform.accounting.application.classification.ClassifyGlAccountCommand
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationService
import com.finaxis.platform.accounting.application.classification.ListAccountClassificationsQuery
import com.finaxis.platform.accounting.application.classification.ListIncompleteAccountsQuery
import com.finaxis.platform.accounting.application.classification.ListReportingLinesQuery
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_CLASSIFICATION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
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
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Accounts are classified to their pack's reporting lines (#521, ADR 0061 D6, D7, A4, A5, B6), on
 * the real services, policy and stores. The pack that requires `CASH_FLOW` is fresh, of market
 * `XA` and the years 2087 to 2088, which are reserved to this class, so no seeded pack is touched.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GlAccountClassificationIntegrationTests(
    private val dsl: DSLContext,
    private val chart: ChartOfAccountsService,
    private val lifecycle: GlAccountLifecycleService,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val classifications = context.getBean(GlAccountClassificationService::class.java)
    private val queries = context.getBean(ClassificationQueryService::class.java)
    private val proposals = context.getBean(PackVersionProposalService::class.java)
    private val decisions = context.getBean(PackVersionDecisionService::class.java)
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs = RegulatoryQueryTestSupport(database.ownerDsl, proposals, decisions)
    private val lines = ReportingLineFixture(database.ownerDsl)
    private val changes = ConfigurationChangeRows(dsl)

    @Test
    fun `submission and approval are refused until the required scheme is classified`() {
        val tenant = tenant()
        val account = create(tenant, "1010", AccountClass.ASSET)

        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) { submit(tenant, account) }
        classify(tenant, account, cashFlow(tenant))
        submit(tenant, account)
        // The line is removed again underneath, so the approval check refuses on its own.
        removeRows(account.id)
        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) { approve(tenant, account) }
        assertEquals("PENDING_APPROVAL", status(account.id))
        ReportingLineFixture.classification(
            dsl,
            tenant.organisationId,
            account.id,
            tenant.cashLine,
        )
        assertEquals(GlAccountStatus.ACTIVE, approve(tenant, account).status)
    }

    @Test
    fun `a line of another pack, expired or of another scheme is refused`() {
        val tenant = tenant()
        val other = tenant()
        val account = create(tenant, "1010", AccountClass.ASSET)
        val expired =
            lines.line(
                LineRow(
                    tenant.packId,
                    lineCode = "OLD",
                    effectiveFrom = FROM.minusYears(3),
                    effectiveTo = FROM.minusDays(1),
                ),
            )
        val returnLine =
            lines.line(LineRow(tenant.packId, scheme = "RETURN_LINE", statementCode = "F1"))

        listOf(
            cash(other.cashLine),
            cash(expired),
            cash(returnLine),
            AccountClassification(ClassificationScheme.RETURN_LINE, "F2", returnLine),
        ).forEach { bad ->
            refused(PostingErrorCodes.CLASSIFICATION_LINE_INVALID) {
                classify(tenant, account, bad)
            }
        }
        assertTrue(classificationsOf(tenant, account.id).isEmpty())
    }

    @Test
    fun `an income account takes no equity component and a header takes nothing`() {
        val tenant = tenant()
        val equity =
            lines.line(LineRow(tenant.packId, scheme = "EQUITY_COMPONENT", lineCode = "RES"))
        val income = create(tenant, "4010", AccountClass.INCOME)
        val header = create(tenant, "1000", AccountClass.ASSET, AccountUsage.HEADER)

        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            classify(
                tenant,
                income,
                AccountClassification(
                    ClassificationScheme.EQUITY_COMPONENT,
                    "EQUITY_COMPONENT",
                    equity,
                ),
            )
        }
        refused(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE) {
            classify(tenant, header, cashFlow(tenant))
        }
    }

    @Test
    fun `a draft is classified by its author alone, and a submitted account by nobody`() {
        val tenant = tenant()
        val account = create(tenant, "1010", AccountClass.ASSET)

        refused(PostingErrorCodes.GL_ACCOUNT_NOT_THE_MAKER) {
            classify(tenant, account, cashFlow(tenant), actor = tenant.checker)
        }
        classify(tenant, account, cashFlow(tenant))
        submit(tenant, account)
        refused(PostingErrorCodes.GL_ACCOUNT_NOT_AMENDABLE) {
            classify(tenant, account, cashFlow(tenant))
        }
    }

    @Test
    fun `a live account is reclassified with one change row and one audit row`() {
        val tenant = tenant()
        val account = active(tenant, "1010")
        val second = lines.line(LineRow(tenant.packId, lineCode = "OTHER"))
        val before = changes.forEntity(tenant.organisationId, account.id).size
        val audits = audits(account.id).size

        classify(tenant, account, cash(second), actor = tenant.checker)

        val added = changes.forEntity(tenant.organisationId, account.id).drop(before)
        assertEquals(
            listOf(
                listOf(
                    "gl_account_classification",
                    "CASH_FLOW.CASH_FLOW",
                    "MODIFY",
                    tenant.cashLine.toString(),
                    second.toString(),
                ),
            ),
            added.map {
                listOf(it.tableAffected, it.columnAffected, it.changeKind, it.oldText, it.newText)
            },
        )
        assertEquals(listOf("gl_account.classify" to "HIGH"), audits(account.id).drop(audits))
        // The same set again writes nothing.
        classify(tenant, account, cash(second))
        assertEquals(before + 1, changes.forEntity(tenant.organisationId, account.id).size)
        assertEquals(audits + 1, audits(account.id).size)
    }

    @Test
    fun `a draft's classification is audited at medium severity`() {
        val tenant = tenant()
        val account = create(tenant, "1010", AccountClass.ASSET)
        val audits = audits(account.id).size

        classify(tenant, account, cashFlow(tenant))

        assertEquals(listOf("gl_account.classify" to "MEDIUM"), audits(account.id).drop(audits))
    }

    @Test
    fun `a required scheme cannot be dropped from a live or withdrawn account`() {
        val tenant = tenant()
        val account = active(tenant, "1010")

        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) { classify(tenant, account) }
        withRequestContext { lifecycle.deactivate(command(tenant, account.id, tenant.maker)) }
        refused(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED) { classify(tenant, account) }
        val second = lines.line(LineRow(tenant.packId, lineCode = "SECOND"))
        assertEquals(listOf(cash(second)), classify(tenant, account, cash(second)))
    }

    @Test
    fun `the report finds an unclassified account and one whose line is of an old pack`() {
        val tenant = tenant()
        val planted = active(tenant, "1010")
        val classified = active(tenant, "1020")
        val elsewhere = active(tenant, "1030")
        val draft = create(tenant, "1040", AccountClass.ASSET)
        removeRows(planted.id)
        removeRows(elsewhere.id)
        ReportingLineFixture.classification(
            dsl,
            tenant.organisationId,
            elsewhere.id,
            tenant().cashLine,
        )

        val page = incomplete(tenant)

        assertEquals(listOf(planted.id, elsewhere.id), page.items.map { it.accountId })
        assertEquals(2, page.totalItems)
        assertEquals(setOf(ClassificationScheme.CASH_FLOW), page.items.first().missing)
        assertTrue(page.items.none { it.accountId == classified.id || it.accountId == draft.id })
        // A scheme that is asked for is reported whether or not the pack requires it.
        val returns = incomplete(tenant, ClassificationScheme.RETURN_LINE)
        assertEquals(3, returns.totalItems)
        assertEquals(0, incomplete(tenant, ClassificationScheme.EQUITY_COMPONENT).totalItems)
    }

    @Test
    fun `the report holds inactive accounts and lines out of their window, never headers`() {
        val tenant = tenant()
        val inactive = active(tenant, "1010")
        removeRows(inactive.id)
        withRequestContext { lifecycle.deactivate(command(tenant, inactive.id, tenant.maker)) }
        val onExpired = onlyOn(tenant, "1020", expiredLine(tenant))
        val onFuture = onlyOn(tenant, "1030", futureLine(tenant))
        val header = create(tenant, "1000", AccountClass.ASSET, AccountUsage.HEADER)
        submit(tenant, header)
        approve(tenant, header)

        val page = incomplete(tenant)

        assertEquals(
            listOf(inactive.id, onExpired.id, onFuture.id),
            page.items.map { it.accountId },
        )
        assertTrue(page.items.all { it.missing == setOf(ClassificationScheme.CASH_FLOW) })
    }

    @Test
    fun `the report is read a page at a time, by code, against the whole total`() {
        val tenant = tenant()
        val ids =
            listOf("1030", "1010", "1020").associateWith { code ->
                active(tenant, code).id.also(::removeRows)
            }

        val pages =
            (0..2).map { page ->
                queries.incomplete(
                    ListIncompleteAccountsQuery(
                        tenant.organisationId,
                        tenant.maker,
                        page = page,
                        pageSize = 1,
                    ),
                )
            }

        assertEquals(
            listOf("1010", "1020", "1030").map { ids.getValue(it) },
            pages.flatMap { page -> page.items.map { it.accountId } },
        )
        assertEquals(listOf(3L, 3L, 3L), pages.map { it.totalItems })
    }

    @Test
    fun `a line out of its window is not listed, and a row on one is not in force`() {
        val tenant = tenant()
        val account = onlyOn(tenant, "1010", expiredLine(tenant))
        futureLine(tenant)

        val page = queries.lines(ListReportingLinesQuery(tenant.organisationId, tenant.maker))

        assertEquals(listOf(tenant.cashLine), page.items.map { it.id })
        assertEquals(1, page.totalItems)
        assertEquals(false, classificationsOf(tenant, account.id).single().inForce)
    }

    @Test
    fun `a user with no grant is refused by the services themselves`() {
        val tenant = tenant()
        val account = active(tenant, "1010")
        val stranger = packs.bareUser("classification-stranger")

        assertFailsWith<MissingPermissionException> {
            classify(tenant, account, cashFlow(tenant), actor = stranger)
        }
        assertFailsWith<MissingPermissionException> {
            queries.classificationsOf(
                ListAccountClassificationsQuery(tenant.organisationId, account.id, stranger),
            )
        }
        assertFailsWith<MissingPermissionException> {
            queries.requirements(tenant.organisationId, stranger)
        }
    }

    @Test
    fun `an account follows a replaced line to its successor without a write`() {
        val tenant = tenant()
        val (old, successor) = replacedLine(tenant)
        val account = onlyOn(tenant, "1010", old)

        assertEquals(emptyList(), incomplete(tenant).items)
        val view = classificationsOf(tenant, account.id).single()
        assertEquals(successor, view.classification.reportingLineId)
        assertEquals("MOVED", view.lineCode)
        assertEquals(true, view.inForce)
        assertEquals(listOf(old), storedLines(account.id))
    }

    @Test
    fun `a draft on a replaced line is submitted and approved`() {
        val tenant = tenant()
        val (old, _) = replacedLine(tenant)
        val account = create(tenant, "1010", AccountClass.ASSET, AccountUsage.POSTABLE)
        ReportingLineFixture.classification(dsl, tenant.organisationId, account.id, old)

        submit(tenant, account)

        assertEquals(GlAccountStatus.ACTIVE, approve(tenant, account).status)
        assertEquals(listOf(old), storedLines(account.id))
    }

    @Test
    fun `the same code of another scheme or pack does not stand in for an ended line`() {
        val tenant = tenant()
        val account = onlyOn(tenant, "1010", expiredLine(tenant))
        lines.line(LineRow(tenant.packId, scheme = "EQUITY_COMPONENT", lineCode = "OLD"))
        lines.line(LineRow(tenant().packId, lineCode = "OLD"))

        assertEquals(listOf(account.id), incomplete(tenant).items.map { it.accountId })
        assertEquals(false, classificationsOf(tenant, account.id).single().inForce)
    }

    @Test
    fun `the lines and requirements are those of the tenant's pack in force`() {
        val tenant = tenant()
        val account = active(tenant, "1010")

        val page =
            queries.lines(
                ListReportingLinesQuery(tenant.organisationId, tenant.maker),
            )
        assertEquals(listOf(tenant.cashLine), page.items.map { it.id })
        val requirements = queries.requirements(tenant.organisationId, tenant.maker)
        assertTrue(requirements.packBound)
        assertEquals(setOf(ClassificationScheme.CASH_FLOW), requirements.requiredSchemes)
        val view = classificationsOf(tenant, account.id).single()
        assertEquals("LINE_1" to true, view.lineCode to view.inForce)
    }

    @Test
    fun `a tenant with no binding can classify nothing and requires nothing`() {
        val tenant = tenant(bound = false)
        val account = create(tenant, "1010", AccountClass.ASSET)

        refused(PostingErrorCodes.CLASSIFICATION_PACK_MISSING) {
            classify(tenant, account, cashFlow(tenant))
        }
        submit(tenant, account)
        assertEquals(GlAccountStatus.ACTIVE, approve(tenant, account).status)
        assertEquals(false, queries.requirements(tenant.organisationId, tenant.maker).packBound)
        assertEquals(0, incomplete(tenant).totalItems)
        assertEquals(
            0,
            queries
                .lines(ListReportingLinesQuery(tenant.organisationId, tenant.maker))
                .totalItems,
        )
    }

    @Test
    fun `with no pack in force an account's rows can still be cleared, but none set`() {
        val tenant = tenant(bound = false)
        val account = create(tenant, "1000", AccountClass.ASSET, AccountUsage.HEADER)
        ReportingLineFixture.classification(
            dsl,
            tenant.organisationId,
            account.id,
            tenant.cashLine,
        )

        refused(PostingErrorCodes.CLASSIFICATION_PACK_MISSING) {
            classify(tenant, account, cashFlow(tenant))
        }
        assertEquals(emptyList(), classify(tenant, account))
        assertEquals(GlAccountStatus.PENDING_APPROVAL, submit(tenant, account).status)
    }

    @Test
    fun `a Kenyan tenant, whose pack lacks the key, approves accounts as before`() {
        val maker = packs.bareUser("classification-kenya")
        val organisationId =
            tenants.createActiveOrganisation("classify-ke", maker, TenantMarket.KENYA)
        val checker = packs.bareUser("classification-kenya-checker")
        tenants.grantTenantAdmin(organisationId, checker)
        val tenant = Tenant(organisationId, maker, checker, UUID(0, 0), UUID(0, 0))
        val account = create(tenant, "1010", AccountClass.ASSET)

        submit(tenant, account)

        assertEquals(GlAccountStatus.ACTIVE, approve(tenant, account).status)
    }

    @Test
    fun `another tenant's account is not found`() {
        val tenant = tenant()
        val other = tenant()
        val account = create(other, "1010", AccountClass.ASSET)

        refused(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND) {
            classify(tenant, account, cashFlow(tenant))
        }
        refused(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND) { classificationsOf(tenant, account.id) }
    }

    private fun tenant(bound: Boolean = true): Tenant {
        val pack = packs.freshPack(MARKET)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == SCHEMES_KEY } +
                ProposedParameter(SCHEMES_KEY, null, """["CASH_FLOW"]""", CITATION)
        packs.approved(
            tenants.createPlatformOperator("classification-maker"),
            tenants.createPlatformOperator("classification-checker"),
            pack,
            FROM,
            parameters,
        )
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        if (bound) {
            bindings.insertBinding(organisationId, pack.id, "ACTIVE", effectiveFrom = FROM)
        }
        val maker = packs.bareUser("classification-actor")
        val checker = packs.bareUser("classification-second")
        listOf(maker, checker).forEach {
            tenants.grantTenantPermissionsWithViews(
                organisationId,
                it,
                "gl_account.create",
                "gl_account.update",
                "gl_account.submit",
                "gl_account.approve",
                "gl_account.deactivate",
            )
        }
        return Tenant(organisationId, maker, checker, pack.id, lines.line(LineRow(pack.id)))
    }

    private fun expiredLine(tenant: Tenant) =
        lines.line(
            LineRow(
                tenant.packId,
                lineCode = "OLD",
                effectiveFrom = FROM.minusYears(3),
                effectiveTo = BUSINESS_DATE.minusDays(1),
            ),
        )

    /** A line of the code MOVED ended yesterday and replaced by a row in force today. */
    private fun replacedLine(tenant: Tenant): Pair<UUID, UUID> {
        val old =
            lines.line(
                LineRow(
                    tenant.packId,
                    lineCode = "MOVED",
                    effectiveTo = BUSINESS_DATE.minusDays(1),
                ),
            )
        val successor =
            lines.line(
                LineRow(tenant.packId, lineCode = "MOVED", effectiveFrom = BUSINESS_DATE),
            )
        return old to successor
    }

    private fun storedLines(accountId: UUID): List<UUID?> =
        dsl
            .select(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID)
            .from(GL_ACCOUNT_CLASSIFICATION)
            .where(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID.eq(accountId))
            .fetch(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID)

    private fun futureLine(tenant: Tenant) =
        lines.line(
            LineRow(tenant.packId, lineCode = "NEXT", effectiveFrom = BUSINESS_DATE.plusDays(1)),
        )

    /** An approved account whose one row is on [lineId], written underneath the service. */
    private fun onlyOn(
        tenant: Tenant,
        code: String,
        lineId: UUID,
    ): GlAccount {
        val account = active(tenant, code)
        removeRows(account.id)
        ReportingLineFixture.classification(dsl, tenant.organisationId, account.id, lineId)
        return account
    }

    private fun create(
        tenant: Tenant,
        code: String,
        accountClass: AccountClass,
        usage: AccountUsage = AccountUsage.POSTABLE,
    ): GlAccount =
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = tenant.organisationId,
                    actorId = tenant.maker,
                    code = AccountCode(code),
                    name = "Account $code",
                    accountClass = accountClass,
                    usage = usage,
                ),
            )
        }

    private fun active(
        tenant: Tenant,
        code: String,
    ): GlAccount {
        val account = create(tenant, code, AccountClass.ASSET)
        classify(tenant, account, cashFlow(tenant))
        submit(tenant, account)
        approve(tenant, account)
        return account
    }

    private fun classify(
        tenant: Tenant,
        account: GlAccount,
        vararg items: AccountClassification,
        actor: UUID = tenant.maker,
    ) = withRequestContext {
        classifications.classify(
            ClassifyGlAccountCommand(tenant.organisationId, actor, account.id, items.toList()),
        )
    }

    private fun classificationsOf(
        tenant: Tenant,
        accountId: UUID,
    ) = queries
        .classificationsOf(
            ListAccountClassificationsQuery(tenant.organisationId, accountId, tenant.maker),
        ).items

    private fun incomplete(
        tenant: Tenant,
        scheme: ClassificationScheme? = null,
    ) = queries.incomplete(
        ListIncompleteAccountsQuery(tenant.organisationId, tenant.maker, scheme),
    )

    private fun submit(
        tenant: Tenant,
        account: GlAccount,
    ) = withRequestContext { lifecycle.submit(command(tenant, account.id, tenant.maker)) }

    private fun approve(
        tenant: Tenant,
        account: GlAccount,
    ) = withRequestContext { lifecycle.approve(command(tenant, account.id, tenant.checker)) }

    private fun command(
        tenant: Tenant,
        accountId: UUID,
        actorId: UUID,
    ) = GlAccountTransitionCommand(tenant.organisationId, accountId, actorId, "Because")

    private fun cashFlow(tenant: Tenant) = cash(tenant.cashLine)

    private fun cash(lineId: UUID) =
        AccountClassification(ClassificationScheme.CASH_FLOW, "CASH_FLOW", lineId)

    private fun removeRows(accountId: UUID) {
        dsl.execute(
            "DELETE FROM public.gl_account_classification WHERE gl_account_id = ?",
            accountId,
        )
    }

    private fun status(accountId: UUID): String? =
        dsl
            .select(GL_ACCOUNT.STATUS)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .fetchOne(GL_ACCOUNT.STATUS)

    private fun audits(accountId: UUID): List<Pair<String, String>> =
        dsl
            .select(AUDIT_EVENT.ACTION, AUDIT_EVENT.SEVERITY)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(accountId))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch()
            .map { it.value1()!! to it.value2()!! }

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
        val cashLine: UUID,
    )

    private companion object {
        const val MARKET = "XA"
        const val CITATION = "ADR 0061 A5"
        const val SCHEMES_KEY = "required_classification_schemes"
        val FROM: LocalDate = LocalDate.of(2087, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2087, 6, 1)
    }
}
