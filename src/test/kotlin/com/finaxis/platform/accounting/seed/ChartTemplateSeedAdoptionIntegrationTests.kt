package com.finaxis.platform.accounting.seed

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.classification.ClassificationQueryService
import com.finaxis.platform.accounting.application.classification.ListIncompleteAccountsQuery
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.template.ChartTemplateAdoptionService
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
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
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The seeded templates are adopted by real tenants of the seeded packs (#525). Requiring schemes,
 * and moving a line code by the runbook, run on a copy of a seeded chart on the test's own pack:
 * no seeded row is changed and no seeded pack gets a version.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartTemplateSeedAdoptionIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val chart: ChartOfAccountsService,
    private val boundary: PostingTransactionBoundary,
    organisations: OrganisationProvisioningService,
    context: ApplicationContext,
) {
    private val adoptions = context.getBean(ChartTemplateAdoptionService::class.java)
    private val queries = context.getBean(ClassificationQueryService::class.java)
    private val lifecycle = context.getBean(GlAccountLifecycleService::class.java)
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val packs =
        RegulatoryQueryTestSupport(
            database.ownerDsl,
            context.getBean(PackVersionProposalService::class.java),
            context.getBean(PackVersionDecisionService::class.java),
        )

    @Test
    fun `each seeded template is adopted whole in each language of its pack`() {
        ChartTemplateSeedV1.packs.forEach { pack ->
            pack.languages.forEach { language -> adoptAndCheck(pack, language) }
        }
    }

    private fun adoptAndCheck(
        pack: ChartTemplateSeedV1.Pack,
        language: String,
    ) {
        val where = "${pack.code} $language"
        val tenant = provisioned(pack)

        val approved = adopt(tenant, templateOf(pack.code), language)

        val expected = ChartTemplateSeedV2.accountsOf(pack.market)
        assertEquals(expected.size, approved.accountCount, where)
        val accounts =
            dsl
                .selectFrom(GL_ACCOUNT)
                .where(GL_ACCOUNT.ORGANISATION_ID.eq(tenant.organisationId))
                .fetch()
        assertEquals(
            expected.map { it.code to it.names.getValue(language) }.toSet(),
            accounts.map { it.accountCode to it.accountName }.toSet(),
            where,
        )
        assertEquals(setOf("ACTIVE"), accounts.map { it.status }.toSet(), where)
        ClassificationScheme.entries
            .filter { it != ClassificationScheme.RETURN_LINE }
            .forEach { assertEquals(0, incomplete(tenant, it), "$where $it") }
        assertEquals(
            expected.mapNotNull { it.designation }.sorted(),
            accounts.mapNotNull { it.designation }.sorted(),
            where,
        )
        assertEquals(
            expected.mapNotNull { it.control }.sorted(),
            accounts.mapNotNull { it.controlSubledgerKind }.sorted(),
            where,
        )
    }

    @Test
    fun `under a version requiring both schemes a new unclassified account is refused`() {
        val tenant = tenantOfCopiedPack()
        // Before the first act: the effective permissions are cached from then on.
        tenants.grantTenantPermissionsWithViews(
            tenant.organisationId,
            tenant.maker,
            AccountingPermissions.GL_ACCOUNT_CREATE,
            AccountingPermissions.GL_ACCOUNT_SUBMIT,
        )
        adopt(tenant, tenant.templateId, "en")
        assertEquals(0, incomplete(tenant, scheme = null))

        val account =
            withRequestContext {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.maker,
                        code = AccountCode("9.9.9"),
                        name = "Unclassified",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.POSTABLE,
                    ),
                )
            }

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    lifecycle.submit(
                        GlAccountTransitionCommand(
                            tenant.organisationId,
                            account.id,
                            tenant.maker,
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.GL_ACCOUNT_UNCLASSIFIED, refusal.code)
    }

    @Test
    fun `the runbook's recipe moves accounts to a new line code and records each move`() {
        val tenant = tenantOfCopiedPack()
        adopt(tenant, tenant.templateId, "en")
        val old = ChartTemplateSeedV2.accountsOf("KE").firstNotNullOf { it.cashFlow }
        val moved = classifiedTo(tenant, old)

        repoint(tenant.packCode, old, "RENAMED_LINE")

        assertEquals(0, classifiedTo(tenant, old))
        assertEquals(moved, classifiedTo(tenant, "RENAMED_LINE"))
        assertEquals(0, incomplete(tenant, ClassificationScheme.CASH_FLOW))
        assertEquals(
            moved,
            database.ownerJdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.configuration_change " +
                    "WHERE organisation_id = ? AND actor_type = 'MIGRATION' " +
                    "AND change_kind = 'MODIFY' AND column_affected = 'CASH_FLOW.CASH_FLOW'",
                Int::class.java,
                tenant.organisationId,
            ),
        )

        // The pack's templates follow, so a later adoption still finds its lines.
        val later = tenantOfPack(tenant.packId, tenant.packCode)
        adopt(later, later.templateId, "en")
        assertEquals(moved, classifiedTo(later, "RENAMED_LINE"))
        assertEquals(0, classifiedTo(later, old))
    }

    /** Runs the SQL block of the runbook, with its psql variables filled in. */
    private fun repoint(
        packCode: String,
        oldCode: String,
        newCode: String,
    ) {
        val variables =
            mapOf(
                "pack_code" to packCode,
                "scheme" to "CASH_FLOW",
                "old_code" to oldCode,
                "new_code" to newCode,
                "from_date" to CUTOVER,
            )
        val block =
            File("docs/operations/publish-classification-schemes.md")
                .readText()
                .substringAfter("<!-- repoint-recipe -->")
                .substringAfter("```sql\n")
                .substringBefore("```")
        val sql =
            variables.entries.fold(block) { text, (name, value) ->
                text.replace(":'$name'", "'$value'")
            }
        TransactionTemplate(database.ownerTransactionManager).execute {
            database.ownerJdbcTemplate.execute(sql)
        }
    }

    private fun classifiedTo(
        tenant: Tenant,
        lineCode: String,
    ): Int =
        database.ownerJdbcTemplate.queryForObject(
            "SELECT count(*) FROM public.gl_account_classification c " +
                "JOIN public.reporting_line l ON l.id = c.reporting_line_id " +
                "WHERE c.organisation_id = ? AND l.line_code = ?",
            Int::class.java,
            tenant.organisationId,
            lineCode,
        )!!

    /** A real tenant of a seeded pack, with the maker and checker split of the seeded roles. */
    private fun provisioned(pack: ChartTemplateSeedV1.Pack): Tenant {
        val market = if (pack.market == "TZ") TenantMarket.TANZANIA else TenantMarket.KENYA
        val organisationId =
            tenants.createActiveOrganisation(
                "seed",
                packs.bareUser("seed-admin"),
                market.copy(packCode = pack.code),
            )
        val templateId = templateOf(pack.code)
        return actors(organisationId, packIdOf(pack.code), pack.code, templateId)
    }

    private fun actors(
        organisationId: UUID,
        packId: UUID,
        packCode: String,
        templateId: UUID,
    ): Tenant {
        val maker = packs.bareUser("seed-maker")
        val checker = packs.bareUser("seed-checker")
        tenants.grantTenantPermissionsWithViews(
            organisationId,
            maker,
            AccountingPermissions.CHART_TEMPLATE_ADOPT,
        )
        tenants.grantTenantPermissionsWithViews(
            organisationId,
            checker,
            AccountingPermissions.CHART_TEMPLATE_APPROVE,
        )
        return Tenant(organisationId, maker, checker, packId, packCode, templateId)
    }

    /**
     * A tenant of a new pack of market `XY` that requires both schemes and holds a copy of the
     * `KE-SASRA-NWDT` lines and template.
     */
    private fun tenantOfCopiedPack(): Tenant {
        val pack = packs.freshPack(MARKET)
        copySeed(pack.id)
        val parameters =
            packs.parametersOf(pack).filterNot { it.parameterKey == SCHEMES_KEY } +
                ProposedParameter(SCHEMES_KEY, null, SCHEMES, "ADR 0061 A5")
        packs.approved(
            tenants.createPlatformOperator("seed-pack-maker"),
            tenants.createPlatformOperator("seed-pack-checker"),
            pack,
            FROM,
            parameters,
        )
        return tenantOfPack(pack.id, pack.packCode)
    }

    private fun tenantOfPack(
        packId: UUID,
        packCode: String,
    ): Tenant {
        val organisationId = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(organisationId, BUSINESS_DATE)
        bindings.insertBinding(organisationId, packId, "ACTIVE", effectiveFrom = FROM)
        return actors(organisationId, packId, packCode, templateOf(packCode))
    }

    private fun copySeed(packId: UUID) {
        val owner = database.ownerJdbcTemplate
        owner.update(
            "INSERT INTO public.reporting_line (pack_id, scheme, statement_code, section, " +
                "line_code, sign, sort_order, labels, effective_from, created_at, updated_at) " +
                "SELECT ?, scheme, statement_code, section, line_code, sign, sort_order, " +
                "labels, effective_from, now(), now() FROM public.reporting_line " +
                "WHERE pack_id = $SOURCE_PACK",
            packId,
        )
        owner.update(
            "INSERT INTO public.chart_template (pack_id, code, version_number, name, status, " +
                "effective_from, created_at, updated_at) SELECT ?, code, version_number, name, " +
                "status, effective_from, now(), now() FROM public.chart_template " +
                "WHERE status = 'ACTIVE' AND pack_id = $SOURCE_PACK",
            packId,
        )
        owner.update(
            "INSERT INTO public.chart_template_account (chart_template_id, account_code, " +
                "parent_code, account_class, account_usage, is_contra_account, " +
                "manual_posting_allowed, is_monetary, control_subledger_kind, designation, " +
                "balance_watch, names, classifications, sort_order, created_at, updated_at) " +
                "SELECT c.id, a.account_code, a.parent_code, a.account_class, a.account_usage, " +
                "a.is_contra_account, a.manual_posting_allowed, a.is_monetary, " +
                "a.control_subledger_kind, a.designation, a.balance_watch, a.names, " +
                "a.classifications, a.sort_order, now(), now() " +
                "FROM public.chart_template_account a " +
                "JOIN public.chart_template s ON s.id = a.chart_template_id " +
                "JOIN public.chart_template c ON c.pack_id = ? AND c.code = s.code " +
                "WHERE s.status = 'ACTIVE' AND s.pack_id = $SOURCE_PACK",
            packId,
        )
    }

    private fun packIdOf(packCode: String): UUID =
        database.ownerJdbcTemplate.queryForObject(
            "SELECT id FROM public.regulatory_pack WHERE pack_code = ?",
            UUID::class.java,
            packCode,
        )!!

    private fun templateOf(packCode: String): UUID =
        database.ownerJdbcTemplate.queryForObject(
            "SELECT t.id FROM public.chart_template t " +
                "JOIN public.regulatory_pack p ON p.id = t.pack_id " +
                "WHERE t.status = 'ACTIVE' AND p.pack_code = ?",
            UUID::class.java,
            packCode,
        )!!

    private fun adopt(
        tenant: Tenant,
        templateId: UUID,
        language: String,
    ): ChartTemplateAdoption {
        val requested =
            withRequestContext {
                adoptions.request(tenant.organisationId, tenant.maker, templateId, language)
            }
        return withRequestContext {
            boundary.execute("chart template approval") {
                adoptions.approve(tenant.organisationId, tenant.checker, requested.id)
            }
        }
    }

    /** The accounts the incomplete report lists to the maker. */
    private fun incomplete(
        tenant: Tenant,
        scheme: ClassificationScheme?,
    ): Long =
        withRequestContext {
            queries
                .incomplete(
                    ListIncompleteAccountsQuery(tenant.organisationId, tenant.maker, scheme),
                ).totalItems
        }

    private class Tenant(
        val organisationId: UUID,
        val maker: UUID,
        val checker: UUID,
        val packId: UUID,
        val packCode: String,
        val templateId: UUID,
    )

    private companion object {
        const val MARKET = "XY"
        const val SCHEMES_KEY = "required_classification_schemes"
        const val SCHEMES = """["CASH_FLOW","EQUITY_COMPONENT"]"""
        const val CUTOVER = "2085-03-01"
        const val SOURCE_PACK =
            "(SELECT id FROM public.regulatory_pack " +
                "WHERE pack_code = '${TestRegulatoryPacks.KENYA}')"
        val FROM: LocalDate = LocalDate.of(2085, 1, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2085, 6, 1)
    }
}
