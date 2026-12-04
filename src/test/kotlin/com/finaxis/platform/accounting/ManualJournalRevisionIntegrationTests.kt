package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.AmendManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ListManualJournalRevisionsQuery
import com.finaxis.platform.accounting.application.manual.ManualJournalDraftContent
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A manual-journal draft's amendment history against PostgreSQL through the production wiring
 * (#387): every version an amendment replaced is kept on `manual_journal_revision`, in the
 * amendment's transaction, read back under `journal.view`, and none of it reaches `audit_event`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ManualJournalRevisionIntegrationTests(
    private val manual: ManualJournalService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)

    @Test
    fun `a draft amended twice shows both earlier versions, and audit_event holds none of them`() {
        val tenant = fx.provisionTenant("manual-revisions")
        val maker = ManualJournalFixture.MAKER
        val draft = fx.create(tenant, maker, "250.00")
        val firstTitle = "Bank charge accrual for Wanjiru Kamau"
        val reference = "BANK-ADVICE-4471"

        amend(
            tenant,
            draft.id,
            fx.content(tenant, "300.00", title = firstTitle, externalReference = reference),
        )
        amend(tenant, draft.id, fx.content(tenant, "350.00", title = "Bank charge, final"))

        val page =
            fx.inContext(tenant, maker) {
                manual.revisions(
                    ListManualJournalRevisionsQuery(tenant.organisationId, draft.id, maker),
                )
            }
        assertEquals(2, page.totalItems, "one revision per amendment")
        val (original, amended) = page.items
        assertEquals(listOf(1, 2), page.items.map { it.revisionNumber })
        assertEquals("Adjustment", original.title, "revision 1 is the version as created")
        assertNull(original.externalReference)
        assertEquals(draft.rowVersion, original.replacedRowVersion)
        assertEquals(
            listOf(BigDecimal("250.00"), BigDecimal("250.00")),
            original.lines.map { it.amount.stripTrailingZeros().setScale(2) },
        )
        assertEquals(
            listOf("Expense", null),
            original.lines.map { it.narrative },
            "every line field survives the round trip",
        )
        assertEquals(firstTitle, amended.title, "revision 2 is the first amendment's version")
        assertEquals(reference, amended.externalReference)
        assertEquals(draft.rowVersion + 1, amended.replacedRowVersion)
        assertEquals(
            BigDecimal("300.00"),
            amended.lines
                .first()
                .amount
                .setScale(2),
        )
        assertTrue(page.items.all { it.amendedBy == maker })
        assertEquals(
            "Bank charge, final",
            fx
                .inContext(tenant, maker) {
                    manual.get(tenant.organisationId, draft.id, maker)
                }.journal.title,
            "the current version stays on the draft",
        )
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            firstTitle,
            reference,
        )
    }

    @Test
    fun `an amendment and its revision commit or roll back together`() {
        val tenant = fx.provisionTenant("manual-revision-atomic")
        val maker = ManualJournalFixture.MAKER
        val draft = fx.create(tenant, maker, "250.00")
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.manualJournalRevisionRows(tenant.organisationId),
                    FoundationAtomicityProbes.manualJournalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        AccountingAuditActions.JOURNAL_AMEND_MANUAL,
                        "SUCCESS",
                    ),
                ),
            )

        harness.assertRollsBackAtomically(IllegalStateException::class) {
            amend(tenant, draft.id, fx.content(tenant, "300.00", title = "Rolled back"))
            error("a failure after the amendment has written everything")
        }
        assertEquals(
            "Adjustment",
            fx
                .inContext(tenant, maker) {
                    manual.get(tenant.organisationId, draft.id, maker)
                }.journal.title,
            "the draft is as it was",
        )

        harness.assertVisibleOnlyAfterCommit(
            mapOf(
                "manual_journal_revision" to 1L,
                "audit_event[journal.amend_manual, SUCCESS]" to 1L,
            ),
        ) {
            amend(tenant, draft.id, fx.content(tenant, "300.00", title = "Committed"))
        }
    }

    private fun amend(
        tenant: ManualJournalFixture.Tenant,
        journalId: UUID,
        content: ManualJournalDraftContent,
    ) = fx.inContext(tenant, ManualJournalFixture.MAKER) {
        manual.amend(
            AmendManualJournalCommand(
                fx.context(tenant, ManualJournalFixture.MAKER),
                journalId,
                fx.currentRowVersion(tenant, journalId),
                content,
            ),
        )
    }
}
