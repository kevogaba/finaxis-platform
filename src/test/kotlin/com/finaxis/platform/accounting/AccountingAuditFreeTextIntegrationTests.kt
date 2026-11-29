package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.manual.AmendManualJournalCommand
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditEventFilter
import com.finaxis.platform.common.audit.AuditQueryService
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Ledger free text stays out of `audit_event` (#366, ADR 0007).
 *
 * `audit_event` is append-only with a retention floor of 2,555 days (`V36`, ADR 0042), so a
 * narrative that lands in it stays at least seven years and cannot be redacted, and every holder of
 * `audit.view` reads it - `IAM_ADMIN` and `PLATFORM_SUPPORT` included, who hold no accounting
 * permission at all. These tests drive a manual journal through every audited step with
 * recognisable text in each field a person types, then read the audit rows back the way the read
 * side does and fail if any of that text is anywhere in them.
 *
 * The other accounting writers (reversal, period lifecycle, chart, rules, reconciliation, rebuild)
 * run the same scan in their own suites, and `AccountingAuditFreeTextRuleTests` proves no other
 * path to `audit_event` exists.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountingAuditFreeTextIntegrationTests(
    private val manual: ManualJournalService,
    private val auditQueries: AuditQueryService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))

    @Test
    fun `a manual journal's narrative, reasons and reference never reach the audit trail`() {
        val run = driveManualJournal("audit-free-text")

        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            run.tenant.organisationId,
            *run.typedText.toTypedArray(),
        )
        assertEquals(
            listOf(
                AccountingAuditActions.JOURNAL_AMEND_MANUAL,
                AccountingAuditActions.JOURNAL_APPROVE,
                AccountingAuditActions.JOURNAL_CREATE_MANUAL,
                AccountingAuditActions.JOURNAL_REJECT,
            ),
            AccountingAuditScan
                .rows(dsl, run.tenant.organisationId)
                .map { it.action }
                .distinct()
                .sorted(),
            "the scan must see every audited manual-journal step, or it proves nothing",
        )
    }

    @Test
    fun `the trail still says how long each typed field was, so a missing one is visible`() {
        val run = driveManualJournal("audit-lengths")

        assertLength(
            run,
            AccountingAuditActions.JOURNAL_CREATE_MANUAL,
            "narrativeLength",
            NARRATIVE,
        )
        assertLength(
            run,
            AccountingAuditActions.JOURNAL_CREATE_MANUAL,
            "externalReferenceLength",
            REFERENCE,
        )
        assertLength(run, AccountingAuditActions.JOURNAL_REJECT, "reasonLength", REJECT_REASON)
        assertLength(run, AccountingAuditActions.JOURNAL_APPROVE, "reasonLength", APPROVE_REASON)
    }

    private fun assertLength(
        run: ManualJournalRun,
        action: String,
        key: String,
        text: String,
    ) {
        val metadata = fx.auditMetadata(run.tenant, action).single()
        assertTrue(Regex(""""$key":\s*${text.length}\b""") in metadata, "$action: $metadata")
    }

    @Test
    fun `an audit viewer with no accounting permission reads no accounting free text`() {
        val run = driveManualJournal("audit-viewer")
        val organisationId = run.tenant.organisationId
        val viewer = fx.newChecker("audit-only-${UUID.randomUUID()}")
        tenants.grantTenantPermissionsWithViews(organisationId, viewer, "audit.view")

        // The viewer is a real audit.view holder with no way into the ledger itself.
        assertFailsWith<ForbiddenOperationException> {
            fx.inContext(run.tenant, viewer) {
                manual.get(organisationId, run.journalId, viewer)
            }
        }

        val page =
            fx.inContext(run.tenant, viewer) {
                auditQueries.search(AuditEventFilter(organisationId, size = PAGE_SIZE), viewer)
            }

        val accounting = page.items.filter { it.action.startsWith("journal.") }
        assertTrue(accounting.size >= EXPECTED_MIN_ROWS, "the viewer must see rows: $accounting")
        accounting.forEach { row ->
            assertEquals(null, row.reason, "${row.action} exposes a reason to audit.view")
            run.typedText.forEach { text ->
                assertTrue(
                    !row.toString().contains(text),
                    "${row.action} exposes \"$text\" to audit.view: $row",
                )
            }
        }
    }

    /** A drafted, amended, submitted, rejected, resubmitted and approved manual journal. */
    private fun driveManualJournal(label: String): ManualJournalRun {
        val tenant = fx.provisionTenant(label)
        val maker = ManualJournalFixture.MAKER
        val checker = tenant.checker
        val draft =
            fx.inContext(tenant, maker) {
                manual.create(
                    CreateManualJournalCommand(
                        fx.context(tenant, maker),
                        fx
                            .content(tenant, "250.00", externalReference = REFERENCE)
                            .copy(narrative = NARRATIVE),
                    ),
                )
            }
        fx.inContext(tenant, maker) {
            manual.amend(
                AmendManualJournalCommand(
                    fx.context(tenant, maker),
                    draft.id,
                    draft.rowVersion,
                    fx
                        .content(tenant, "260.00", externalReference = AMENDED_REFERENCE)
                        .copy(narrative = AMENDED_NARRATIVE),
                ),
            )
        }
        fx.submit(tenant, maker, draft.id)
        fx.inContext(tenant, checker) {
            manual.reject(transition(tenant, checker, draft.id, REJECT_REASON))
        }
        fx.submit(tenant, maker, draft.id)
        fx.inContext(tenant, checker) {
            manual.approve(transition(tenant, checker, draft.id, APPROVE_REASON))
        }
        return ManualJournalRun(
            tenant = tenant,
            journalId = draft.id,
            typedText =
                listOf(
                    NARRATIVE,
                    AMENDED_NARRATIVE,
                    REFERENCE,
                    AMENDED_REFERENCE,
                    REJECT_REASON,
                    APPROVE_REASON,
                ),
        )
    }

    private fun transition(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        journalId: UUID,
        reason: String,
    ) = ManualJournalTransitionCommand(fx.context(tenant, actor), journalId, reason)

    private data class ManualJournalRun(
        val tenant: ManualJournalFixture.Tenant,
        val journalId: UUID,
        val typedText: List<String>,
    )

    private companion object {
        const val NARRATIVE = "Reclass Wanjiru Kamau plot 77 deposit"
        const val AMENDED_NARRATIVE = "Reclass Otieno Ouma plot 12 shares"
        const val REFERENCE = "BANK-ADVICE-TX-9917"
        const val AMENDED_REFERENCE = "BANK-ADVICE-TX-9918"
        const val REJECT_REASON = "Customer Hassan Abdi disputes the amount"
        const val APPROVE_REASON = "Hassan Abdi confirmed by phone"
        const val PAGE_SIZE = 100
        const val EXPECTED_MIN_ROWS = 4
    }
}
