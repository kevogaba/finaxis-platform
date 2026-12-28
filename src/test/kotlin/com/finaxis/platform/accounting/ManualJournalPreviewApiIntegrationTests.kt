package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.AccountingSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.web.servlet.request
    .SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a manual journal would post, asked before anyone approves it: the lines the engine would
 * write, the realised gain or loss of a settlement included, or what would refuse them. The
 * approval that follows writes exactly what the preview showed, and the preview itself nothing.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ManualJournalPreviewApiIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val manual: ManualJournalService,
    jdbcTemplate: JdbcTemplate,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        ManualJournalFixture(
            dsl,
            manual,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )
    private val chart = AccountingSchemaFixture(jdbcTemplate)
    private val json = JsonMapper.builder().build()

    @Test
    fun `a settlement shows its realised gain, and its approval posts what was shown`() {
        val tenant = tenant("preview-settle")
        val receivable = foreignReceivable(tenant)
        chart.insertAccount(
            tenant.organisationId,
            "4990",
            accountClass = "INCOME",
            designation = "FX_REALISED",
        )
        post(tenant, booking(tenant, receivable, "1000.00", "129.5", "129500.00"))
        val draft =
            fx.createLines(
                tenant,
                tenant.maker,
                collection(tenant, receivable, "400.00", "132", "52800.00"),
            )
        val journals = fx.journalCount(tenant)

        val shown = preview(tenant, draft.id)

        assertEquals(0, shown.get("problems").size(), "$shown")
        assertEquals("KES", shown.get("functional_currency_code").asString())
        assertEquals(
            listOf("DEBIT 52800 false", "CREDIT 51800 false", "CREDIT 1000 true"),
            shown.get("lines").values().map {
                "${it.text("side")} ${it.plain("functional_amount")} " +
                    it.get("added_on_posting").asBoolean()
            },
        )
        assertEquals("52800", shown.get("lines").get(1).plain("market_functional_amount"))
        assertEquals("4990", shown.get("lines").get(2).text("account_code"))
        assertEquals("52800", shown.plain("total_debit_functional"))
        assertEquals("52800", shown.plain("total_credit_functional"))
        assertEquals(journals, fx.journalCount(tenant), "a preview posts nothing")
        assertEquals("DRAFT", statusOf(draft.id))

        val entry = approve(tenant, draft.id)
        assertEquals(
            shown.get("lines").values().map {
                "${it.text("account_id")} ${it.text("side")} ${it.plain("functional_amount")}"
            },
            postedLines(entry),
        )
    }

    @Test
    fun `a settlement of more than the balance is told, with the lines as they were written`() {
        val tenant = tenant("preview-over")
        val receivable = foreignReceivable(tenant)
        chart.insertAccount(
            tenant.organisationId,
            "4990",
            accountClass = "INCOME",
            designation = "FX_REALISED",
        )
        post(tenant, booking(tenant, receivable, "100.00", "129.5", "12950.00"))
        val draft =
            fx.createLines(
                tenant,
                tenant.maker,
                collection(tenant, receivable, "400.00", "132", "52800.00"),
            )

        val shown = preview(tenant, draft.id)

        assertEquals(listOf("accounting.settlement_not_reducing"), shown.codes())
        assertEquals(2, shown.get("lines").size())
        assertTrue(shown.get("total_debit_functional").isNull)
    }

    @Test
    fun `a settlement is told that the realised account is not approved, as its approval would`() {
        val tenant = tenant("preview-unapproved")
        val receivable = foreignReceivable(tenant)
        chart.insertAccount(
            tenant.organisationId,
            "4990",
            accountClass = "INCOME",
            status = "PENDING_APPROVAL",
            designation = "FX_REALISED",
        )
        post(tenant, booking(tenant, receivable, "1000.00", "129.5", "129500.00"))
        val draft =
            fx.createLines(
                tenant,
                tenant.maker,
                collection(tenant, receivable, "400.00", "132", "52800.00"),
            )

        val shown = preview(tenant, draft.id)

        assertEquals(listOf("accounting.account_not_postable"), shown.codes())
        assertEquals(2, shown.get("lines").size())
    }

    @Test
    fun `where the journal cannot post and what is wrong with its lines are told together`() {
        val tenant = tenant("preview-problems")
        val receivable = foreignReceivable(tenant)
        val draft =
            fx.createLines(
                tenant,
                tenant.maker,
                listOf(
                    line(1, receivable, PostingSide.DEBIT, "100.00", "USD"),
                    line(2, tenant.cashAccountId, PostingSide.CREDIT, "12950.00"),
                ),
            )
        fx.setPeriodStatus(tenant, "CLOSED")

        val codes = preview(tenant, draft.id).codes()

        assertEquals("accounting.fiscal_period_closed", codes.first())
        assertEquals(2, codes.size, "the closed period and the line with no conversion: $codes")

        fx.setPeriodStatus(tenant, "OPEN")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, false)
            .where(GL_ACCOUNT.ID.eq(tenant.cashAccountId))
            .execute()
        assertEquals(1, preview(tenant, draft.id).codes().size)
    }

    @Test
    fun `a waiting journal has a preview, and a posted or unknown one has none`() {
        val tenant = tenant("preview-status")
        val other = tenant("preview-other")
        val draft = fx.create(tenant, tenant.maker, "100.00")
        fx.submit(tenant, tenant.maker, draft.id)
        assertEquals(emptyList(), preview(tenant, draft.id).codes(), "one that waits has one too")

        request(other, draft.id).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("accounting.manual_journal_not_found") }
        }
        request(tenant, draft.id, authorities = emptySet())
            .andExpect { status { isForbidden() } }
        approve(tenant, draft.id, submitted = true)
        request(tenant, draft.id).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("accounting.manual_journal_transition_not_allowed") }
        }
    }

    private fun tenant(label: String) = fx.provisionTenant(label, fx.newUser(label))

    /** A monetary USD receivable that takes manual journals. */
    private fun foreignReceivable(tenant: ManualJournalFixture.Tenant): UUID {
        val id = fx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.IS_MONETARY, true)
            .where(GL_ACCOUNT.ID.eq(id))
            .execute()
        return id
    }

    private fun booking(
        tenant: ManualJournalFixture.Tenant,
        receivable: UUID,
        amount: String,
        rate: String,
        functional: String,
    ) = listOf(
        line(1, receivable, PostingSide.DEBIT, amount, "USD", rate, functional),
        line(2, tenant.cashAccountId, PostingSide.CREDIT, functional),
    )

    private fun collection(
        tenant: ManualJournalFixture.Tenant,
        receivable: UUID,
        amount: String,
        rate: String,
        functional: String,
    ) = listOf(
        line(1, tenant.cashAccountId, PostingSide.DEBIT, functional),
        line(2, receivable, PostingSide.CREDIT, amount, "USD", rate, functional)
            .copy(settlesAtCarrying = true),
    )

    @Suppress("LongParameterList") // Test helper; one value of the line each.
    private fun line(
        number: Int,
        account: UUID,
        side: PostingSide,
        amount: String,
        currency: String = "KES",
        rate: String? = null,
        functional: String? = null,
    ) = ManualJournalLine(
        lineNumber = number,
        accountId = account,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = currency,
        narrative = null,
        functionalPerUnitRate = rate?.let(::BigDecimal),
        functionalAmount = functional?.let(::BigDecimal),
    )

    private fun post(
        tenant: ManualJournalFixture.Tenant,
        lines: List<ManualJournalLine>,
    ) = approve(tenant, fx.createLines(tenant, tenant.maker, lines).id)

    /** Submits and approves; the posted journal's id. */
    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        id: UUID,
        submitted: Boolean = false,
    ): UUID {
        if (!submitted) {
            fx.submit(tenant, tenant.maker, id)
        }
        return fx.inContext(tenant, tenant.checker) {
            manual
                .approve(ManualJournalTransitionCommand(fx.context(tenant, tenant.checker), id))
                .receipt.journalEntryId
        }
    }

    private fun postedLines(journalEntryId: UUID): List<String> =
        dsl
            .selectFrom(JOURNAL_LINE)
            .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))
            .orderBy(JOURNAL_LINE.LINE_NUMBER)
            .fetch()
            .map {
                val amount = plain(requireNotNull(it.functionalAmount))
                "${it.glAccountId} ${it.direction} $amount"
            }

    private fun statusOf(id: UUID): String? =
        dsl
            .select(MANUAL_JOURNAL.STATUS)
            .from(MANUAL_JOURNAL)
            .where(MANUAL_JOURNAL.ID.eq(id))
            .fetchOne(MANUAL_JOURNAL.STATUS)

    private fun preview(
        tenant: ManualJournalFixture.Tenant,
        id: UUID,
    ): JsonNode =
        request(tenant, id)
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString
            .let { json.readTree(it) }

    private fun request(
        tenant: ManualJournalFixture.Tenant,
        id: UUID,
        authorities: Set<String> = setOf("journal.view"),
    ): ResultActionsDsl =
        mockMvc.get("${ApiPaths.ACCOUNTING_MANUAL_JOURNALS}/$id/preview") {
            with(authentication(token(tenant, authorities)))
        }

    private fun token(
        tenant: ManualJournalFixture.Tenant,
        authorities: Set<String>,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = tenant.maker,
            keycloakSubject = "user-${tenant.maker}",
            organisationId = tenant.organisationId,
            membershipId = uuidV7(),
            branchId = tenant.branchId,
            email = "${tenant.maker}@journal-preview.test",
            fullName = "Journal preview reader",
            permissions = authorities,
        ),
    )

    private fun JsonNode.codes(): List<String> = get("problems").values().map { it.text("code") }

    private fun JsonNode.text(field: String): String = get(field).asString()

    private fun JsonNode.plain(field: String): String = plain(BigDecimal(text(field)))

    private fun plain(amount: BigDecimal): String = amount.stripTrailingZeros().toPlainString()
}
