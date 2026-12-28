package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A control-account line of an opening batch is approved only against its product's sub-ledger
 * detail, and the posted line carries the batch as its subledger reference (#520, ADR 0061 D6).
 * This context registers a test provider; the main opening class proves the refusal without one.
 */
@Import(PostgresTestConfiguration::class, OpeningTestSubledgerDetailConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // the test wires the services and beans it drives, one each
class OpeningBalanceControlSubledgerIntegrationTests(
    private val preparation: OpeningBatchPreparationService,
    private val posting: OpeningBatchPostingService,
    private val boundary: PostingTransactionBoundary,
    private val detail: OpeningTestSubledgerDetail,
    private val dsl: DSLContext,
    manual: com.finaxis.platform.accounting.application.manual.ManualJournalService,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))

    @Test
    fun `a control line posts against matching detail and carries the batch as its reference`() {
        val tenant = provision("ctl-match")
        val control = control(tenant)
        val batchId =
            submittedControlBatch(tenant, control) { id ->
                detail.totalsByBatch[id] = listOf(total(signed = "-75.00", itemCount = 1))
            }

        val posted = approve(tenant, batchId)

        assertEquals(OpeningBatchStatus.POSTED, posted.batch.status)
        val references =
            dsl
                .select(JOURNAL_LINE.SUBLEDGER_REFERENCE)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.GL_ACCOUNT_ID.eq(control))
                .fetch(JOURNAL_LINE.SUBLEDGER_REFERENCE)
        assertEquals(listOf(batchId.toString()), references)
        // The owner is told once, with the journal its own positions are opened under.
        val told = detail.postings.single { it.batchId == batchId }
        assertEquals(tenant.organisationId, told.organisationId)
        assertEquals(tenant.checker, told.actorId)
        assertEquals(
            posted.receipt.journals.associate { it.branchId to it.journalEntryId },
            told.journalByBranch,
        )
        assertEquals(emptyList(), detail.reversals.filter { it.batchId == batchId })
    }

    @Test
    fun `an owner that cannot open its positions refuses the approval whole`() {
        val tenant = provision("ctl-owner-refuses")
        val control = control(tenant)
        val batchId =
            submittedControlBatch(tenant, control) { id ->
                detail.totalsByBatch[id] = listOf(total(signed = "-75.00", itemCount = 1))
                detail.refusedBatches += id
            }

        assertFailsWith<IllegalStateException> { approve(tenant, batchId) }

        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batchId))
        assertEquals(0, journalCount(tenant))
    }

    @Test
    fun `a control line whose detail changed after submission refuses the approval`() {
        val tenant = provision("ctl-changed")
        val control = control(tenant)
        val batchId =
            submittedControlBatch(tenant, control) { id ->
                detail.totalsByBatch[id] = listOf(total(signed = "-75.00", itemCount = 1))
            }
        // The position moved after submission: the approval judges the detail as it now stands.
        detail.totalsByBatch[batchId] = listOf(total(signed = "-70.00", itemCount = 1))

        val refusal = assertFailsWith<ApplicationException> { approve(tenant, batchId) }

        assertEquals(PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_MISMATCH, refusal.code)
        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, status(batchId))
        assertEquals(0, journalCount(tenant))
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun provision(label: String): ManualJournalFixture.Tenant {
        val tenant = fx.provisionTenant(label)
        for (actor in listOf(tenant.maker, tenant.checker)) {
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_PREPARE,
            )
            fx.grantDirectly(
                tenant.organisationId,
                actor,
                AccountingPermissions.OPENING_BALANCE_APPROVE,
            )
        }
        return tenant
    }

    private fun control(tenant: ManualJournalFixture.Tenant): UUID =
        JournalSchemaFixture(dsl).insertControlAccount(
            tenant.organisationId,
            "2200",
            "LIABILITY",
            ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        )

    /**
     * Cash debited and the control account credited by 75.00, submitted by the maker. [detailFor]
     * sets the sub-ledger totals for the draft's identifier before submission, which checks them.
     */
    private fun submittedControlBatch(
        tenant: ManualJournalFixture.Tenant,
        control: UUID,
        detailFor: (UUID) -> Unit,
    ): UUID =
        fx.inContext(tenant, tenant.maker) {
            val context = AccountingContext(tenant.organisationId, null, tenant.maker)
            val draft = preparation.create(context, null, "Savings")
            detailFor(draft.id)
            val lines =
                listOf(
                    line(1, tenant.cashAccountId, PostingSide.DEBIT),
                    line(2, control, PostingSide.CREDIT),
                )
            preparation
                .replaceLines(context, draft.id, lines, draft.rowVersion)
                .let { preparation.submit(context, it.id).id }
        }

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        batchId: UUID,
    ) = boundary.execute("opening approve") {
        fx.inContext(tenant, tenant.checker) {
            posting.approve(
                AccountingContext(tenant.organisationId, null, tenant.checker),
                batchId,
                reason = null,
            )
        }
    }

    private fun status(batchId: UUID): OpeningBatchStatus {
        val value =
            dsl
                .select(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.STATUS)
                .from(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH)
                .where(
                    com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.ID.eq(
                        batchId,
                    ),
                ).fetchOne(com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH.STATUS)
        return OpeningBatchStatus.valueOf(checkNotNull(value) { "the batch exists" })
    }

    private fun journalCount(tenant: ManualJournalFixture.Tenant): Int = fx.journalCount(tenant)

    private fun total(
        signed: String,
        itemCount: Long,
    ) = OpeningDetailTotal(
        branchId = null,
        currencyCode = "KES",
        signedAmount = BigDecimal(signed),
        signedFunctionalAmount = BigDecimal(signed),
        itemCount = itemCount,
    )

    private fun line(
        number: Int,
        accountId: UUID,
        side: PostingSide,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = null,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal("75.00"),
        currencyCode = "KES",
        exchangeRate = null,
        subledgerItemCount = 1,
    )
}
