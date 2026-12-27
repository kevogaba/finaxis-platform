package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalQueryService
import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.accounting.application.approvals.PendingAccountingApprovalStore
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * What awaits an accounting approval, read from the eleven tables that hold it: one pending record
 * of each type, planted by [PendingApprovalFixture].
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PendingAccountingApprovalIntegrationTests(
    private val dsl: DSLContext,
    private val store: PendingAccountingApprovalStore,
    private val service: AccountingApprovalQueryService,
    manual: ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val pending = PendingApprovalFixture(dsl)

    @Test
    fun `one record of each type is listed under its own label`() {
        val books = books("approvals-each")
        val planted = pending.plantOneOfEach(books)

        val listed = page(books, fx.newUser("approvals-reader"))

        assertEquals(
            mapOf(
                AccountingApprovalType.GL_ACCOUNT to "1500 Petty cash",
                AccountingApprovalType.MANUAL_JOURNAL to "Rent accrual December",
                AccountingApprovalType.FISCAL_PERIOD_CLOSE to
                    "${planted.yearCode} ${planted.periodName}",
                AccountingApprovalType.POSTING_RULE_VERSION to "LOAN_FEE v3",
                AccountingApprovalType.EXCHANGE_RATE to "USD CLOSING 31-12-2026",
                AccountingApprovalType.EXCHANGE_RATE_TOLERANCE to "Default",
                AccountingApprovalType.ACCOUNT_MAPPING_SET to "LOANS Loan accounts",
                AccountingApprovalType.OPENING_BALANCE to "01-01-2026",
                AccountingApprovalType.CHART_TEMPLATE_ADOPTION to "SACCO-GENERIC v1",
                AccountingApprovalType.SURPLUS_APPROPRIATION to "31-12-2025",
                AccountingApprovalType.BALANCE_WATCH_THRESHOLD to "Suspense",
            ),
            listed.associate { it.type to it.label },
        )
        assertEquals(planted.ids, listed.associate { it.type to it.recordId })
        assertEquals(
            planted.ids.keys.associateWith { if (it in SUBMITTED_BY_ANOTHER) "Heir" else "Maker" },
            listed.associate { it.type to it.submittedBy?.displayName },
        )
        assertEquals(
            mapOf(AccountingApprovalType.MANUAL_JOURNAL to books.branch),
            listed.filter { it.branchId != null }.associate { it.type to it.branchId },
        )
        assertEquals(
            mapOf(
                AccountingApprovalType.FISCAL_PERIOD_CLOSE to books.period,
                AccountingApprovalType.POSTING_RULE_VERSION to planted.rule,
            ),
            listed.filter { it.parentRecordId != null }.associate { it.type to it.parentRecordId },
        )
        assertEquals(setOf(pending.submittedAt.toInstant()), listed.map { it.submittedAt }.toSet())
    }

    @Test
    fun `its maker and its last submitter do not see a record, and an earlier submitter does`() {
        val books = books("approvals-own")
        pending.plantOneOfEach(books)

        assertEquals(emptySet(), types(books, books.maker))
        assertEquals(
            AccountingApprovalType.entries.toSet() - SUBMITTED_BY_ANOTHER,
            types(books, books.submitter),
        )
        assertEquals(
            AccountingApprovalType.entries.toSet(),
            types(books, books.earlierSubmitter),
        )
    }

    @Test
    fun `a decided record and another tenant's are not there`() {
        val books = books("approvals-decided")
        val others = books("approvals-others")
        val planted = pending.plantOneOfEach(books)
        val reader = fx.newUser("approvals-decided-reader")

        assertEquals(emptySet(), types(others, reader))

        AccountingApprovalType.entries.forEach { type ->
            assertEquals(true, type in types(books, reader), "$type is listed until decided")
            pending.decide(type, planted.ids.getValue(type), reader)
            assertEquals(false, type in types(books, reader), "$type is still listed")
        }
    }

    @Test
    fun `someone holding one approval permission is shown that type alone`() {
        val books = books("approvals-one")
        pending.plantOneOfEach(books)
        val approver = fx.newUser("approvals-one-approver")
        tenants.grantTenantPermissionsWithViews(
            books.organisationId,
            approver,
            AccountingPermissions.EXCHANGE_RATE_APPROVE,
        )
        val only = AccountingApprovalType.EXCHANGE_RATE

        assertEquals(mapOf(only to 1L), service.pendingCounts(books.organisationId, approver))
        assertEquals(
            listOf(only),
            service.list(books.organisationId, approver, null, 0, null).items.map { it.type },
        )
        assertFailsWith<MissingPermissionException> {
            service.pendingCounts(books.organisationId, fx.newUser("approvals-one-stranger"))
        }
    }

    @Test
    fun `equal submission times still page every record once, and the counts agree`() {
        val books = books("approvals-pages")
        pending.plantOneOfEach(books)
        pending.plantRate(books, "EUR")
        val reader = fx.newUser("approvals-pages-reader")
        val all = AccountingApprovalType.entries.toSet()

        val walked =
            (0L..12L).flatMap { store.page(books.organisationId, reader, all, it, 1) }

        assertEquals(page(books, reader), walked)
        assertEquals(12, walked.map { it.recordId }.toSet().size)
        assertEquals(
            walked.groupingBy { it.type }.eachCount().mapValues { it.value.toLong() },
            store.counts(books.organisationId, reader, all),
        )
    }

    @Test
    fun `the oldest submission is first, and only the types asked for are read`() {
        val books = books("approvals-order")
        val newer = pending.plantRate(books, "USD", pending.submittedAt.plusDays(1))
        val older = pending.plantRate(books, "EUR", pending.submittedAt.minusDays(1))
        pending.plantGlAccount(books)
        val reader = fx.newUser("approvals-order-reader")
        val rates = setOf(AccountingApprovalType.EXCHANGE_RATE)

        assertEquals(
            listOf(older, newer),
            store.page(books.organisationId, reader, rates, 0, 10).map { it.recordId },
        )
        assertEquals(
            mapOf(AccountingApprovalType.EXCHANGE_RATE to 2L),
            store.counts(books.organisationId, reader, rates),
        )
    }

    @Test
    fun `a submitter outside the tenant is not named`() {
        val books = books("approvals-outside").copy(maker = fx.newUser("approvals-platform"))
        pending.plantRate(books, "USD")

        assertNull(page(books, fx.newUser("approvals-outside-reader")).single().submittedBy)
    }

    private fun books(label: String): PendingApprovalFixture.Books {
        val tenant = fx.provisionTenant(label, fx.newUser(label))
        val submitter = fx.newAdministrator(tenant, "$label-heir")
        name(tenant.maker, "Maker")
        name(submitter, "Heir")
        return PendingApprovalFixture.Books(
            organisationId = tenant.organisationId,
            branch = tenant.branchId,
            period = tenant.periodId,
            maker = tenant.maker,
            submitter = submitter,
            earlierSubmitter = tenant.checker,
        )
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

    private fun page(
        books: PendingApprovalFixture.Books,
        reader: UUID,
    ) = store.page(
        books.organisationId,
        reader,
        AccountingApprovalType.entries.toSet(),
        offset = 0,
        limit = 100,
    )

    private fun types(
        books: PendingApprovalFixture.Books,
        reader: UUID,
    ) = page(books, reader).map { it.type }.toSet()

    private companion object {
        /** The types whose submitter need not be their maker; a proposal's maker submits it. */
        val SUBMITTED_BY_ANOTHER =
            setOf(
                AccountingApprovalType.GL_ACCOUNT,
                AccountingApprovalType.MANUAL_JOURNAL,
                AccountingApprovalType.POSTING_RULE_VERSION,
                AccountingApprovalType.ACCOUNT_MAPPING_SET,
                AccountingApprovalType.OPENING_BALANCE,
                AccountingApprovalType.CHART_TEMPLATE_ADOPTION,
                AccountingApprovalType.SURPLUS_APPROPRIATION,
            )
    }
}
