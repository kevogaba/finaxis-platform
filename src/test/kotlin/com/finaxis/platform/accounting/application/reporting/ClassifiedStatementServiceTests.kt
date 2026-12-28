package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.classification.ClassificationRequirements
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationStore
import com.finaxis.platform.accounting.application.classification.IncompleteAccount
import com.finaxis.platform.accounting.application.classification.ReportingLineStore
import com.finaxis.platform.accounting.application.classification.ReportingPack
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.opening.OpeningBatchStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The refusals and the dates of the classified statements (#526), on mocked ports. */
class ClassifiedStatementServiceTests {
    private val organisation = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val cashId = UUID.randomUUID()
    private val cashLine = line("CASH_EQUIVALENTS", CashFlowSection.CASH, mapOf("en" to "Cash"))
    private val pack =
        ReportingPack(
            UUID.randomUUID(),
            emptySet(),
            listOf("en", "sw"),
            UUID.randomUUID(),
            "en",
        )

    private val snapshot = mock<LedgerBalanceSnapshot>()
    private val movements = mock<StatementMovementQueries>()
    private val chart = mock<ChartReportingQueries>()
    private val requirements = mock<ClassificationRequirements>()
    private val lines = mock<ReportingLineStore>()
    private val classifications = mock<GlAccountClassificationStore>()
    private val openings = mock<OpeningBatchStore>()
    private val tenants = mock<AccountingTenantLookup>()
    private val permissions = mock<AccountingPermissionGuard>()
    private val telemetry = mock<AccountingTelemetry>()

    private val service =
        ClassifiedStatementService(
            snapshot,
            movements,
            chart,
            requirements,
            lines,
            classifications,
            BooksOpening(openings),
            ReportWindowResolver(mock()),
            tenants,
            permissions,
            { _, _ -> },
            telemetry,
        )

    @Test
    fun `the permission is asked before any store is read`() {
        whenever(permissions.requireTenantPermission(any(), any(), any()))
            .doThrow(MissingPermissionException("accounting_report.view"))

        assertFailsWith<MissingPermissionException> { service.cashFlowStatement(query()) }
        assertFailsWith<MissingPermissionException> { service.changesInEquity(query()) }

        verifyNoInteractions(
            snapshot,
            movements,
            chart,
            requirements,
            lines,
            classifications,
            openings,
            tenants,
        )
    }

    @Test
    fun `a tenant with no pack in force is refused`() {
        ready()
        whenever(requirements.packOf(organisation)).doReturn(null)

        refused(PostingErrorCodes.CLASSIFICATION_PACK_MISSING) {
            service.cashFlowStatement(query())
        }
    }

    @Test
    fun `the language defaults to the pack's and is refused when unsupported or unlabelled`() {
        ready()

        assertEquals("en", service.cashFlowStatement(query()).languageCode)
        refused(PostingErrorCodes.STATEMENT_LANGUAGE_UNAVAILABLE) {
            service.cashFlowStatement(query(languageCode = "fr"))
        }
        // Supported by the pack, but the line has no label in it.
        refused(PostingErrorCodes.STATEMENT_LANGUAGE_UNAVAILABLE) {
            service.cashFlowStatement(query(languageCode = "sw"))
        }
    }

    @Test
    fun `fifty unclassified codes are named and the rest counted`() {
        ready()
        whenever(classifications.countIncomplete(any())).doReturn(51L)
        whenever(classifications.listIncomplete(any(), eq(0L), eq(50)))
            .doReturn((1..50).map { incomplete("C$it") })

        val refusal =
            assertFailsWith<ApplicationException> { service.cashFlowStatement(query()) }

        assertEquals(PostingErrorCodes.STATEMENT_ACCOUNTS_UNCLASSIFIED, refusal.code)
        assertTrue(refusal.safeDetail.contains("C1, C2"), refusal.safeDetail)
        assertTrue(refusal.safeDetail.contains("C50 and 1 more."), refusal.safeDetail)
    }

    @Test
    fun `figures that do not reach the closing cash are refused and recorded`() {
        ready()
        // Cash with no offsetting account: the ledger's classes do not balance.
        whenever(
            snapshot.balancesAsOf(eq(organisation), anyOrNull(), eq("KES"), eq(TO)),
        ).doReturn(mapOf(cashId to signed("10")))

        refused(PostingErrorCodes.CASH_FLOW_UNRECONCILED) {
            service.cashFlowStatement(query())
        }
        refused(PostingErrorCodes.CHANGES_IN_EQUITY_UNRECONCILED) {
            service.changesInEquity(query())
        }

        verify(telemetry).integrityViolation(IntegrityCheck.CASH_FLOW, organisation)
        verify(telemetry).integrityViolation(IntegrityCheck.CHANGES_IN_EQUITY, organisation)
    }

    @Test
    fun `the figures cover the window from the day after an opening inside it`() {
        ready()

        fun coversFrom(opened: LocalDate?): LocalDate? {
            val batches =
                listOfNotNull(
                    opened?.let { date ->
                        mock<OpeningBatch> { on { openingDate }.doReturn(date) }
                    },
                )
            whenever(openings.list(organisation, OpeningBatchStatus.POSTED, 0, 1))
                .doReturn(batches)
            val dates = service.cashFlowStatement(query()).current.dates
            assertEquals(opened, dates.booksOpenedOn)
            return dates.coversFrom
        }

        assertEquals(FROM, coversFrom(null))
        assertEquals(FROM, coversFrom(FROM.minusDays(1)))
        assertEquals(FROM.plusDays(10), coversFrom(FROM.plusDays(9)))
        assertEquals(FROM.plusDays(1), coversFrom(FROM))
        assertNull(coversFrom(TO))
        // Books opened after the window: it speaks of no day.
        assertNull(coversFrom(TO.plusDays(30)))
    }

    @Test
    fun `an equity account stored on a cash line is named and raises no alert`() {
        ready()
        val shares = account(cashId, "3100", AccountClass.EQUITY)
        whenever(chart.accountsById(organisation)).doReturn(mapOf(cashId to shares))
        whenever(
            snapshot.balancesAsOf(eq(organisation), anyOrNull(), eq("KES"), eq(TO)),
        ).doReturn(mapOf(cashId to signed("-10")))

        val refusal =
            assertFailsWith<ApplicationException> { service.cashFlowStatement(query()) }

        assertEquals(PostingErrorCodes.CLASSIFICATION_NOT_APPLICABLE, refusal.code)
        assertTrue("3100" in refusal.safeDetail, refusal.safeDetail)
        verifyNoInteractions(telemetry)
    }

    private fun account(
        id: UUID,
        code: String,
        accountClass: AccountClass,
    ) = ReportingAccount(id, code, code, accountClass, AccountUsage.POSTABLE, false, "KES")

    private fun ready() {
        whenever(requirements.packOf(organisation))
            .doReturn(ClassificationRequirements.ActivePack(pack, TO))
        whenever(lines.list(any(), any(), any())).doReturn(listOf(cashLine))
        whenever(classifications.linesByAccount(any(), any(), any(), any()))
            .doReturn(mapOf(cashId to cashLine.id))
        whenever(tenants.functionalCurrencyOf(organisation)).doReturn("KES")
        whenever(chart.accountsById(organisation))
            .doReturn(mapOf(cashId to account(cashId, "1000", AccountClass.ASSET)))
    }

    private fun query(languageCode: String? = null) =
        ClassifiedStatementQuery(
            organisationId = organisation,
            actorId = actor,
            fromDate = FROM,
            toDate = TO,
            languageCode = languageCode,
        )

    private fun line(
        code: String,
        section: CashFlowSection,
        labels: Map<String, String>,
    ) = ReportingLine(
        UUID.randomUUID(),
        UUID.randomUUID(),
        ClassificationScheme.CASH_FLOW,
        "CASH_FLOW",
        section,
        code,
        null,
        1,
        1,
        labels,
        LocalDate.of(2000, 1, 1),
        null,
    )

    private fun incomplete(code: String) =
        IncompleteAccount(
            UUID.randomUUID(),
            code,
            code,
            AccountClass.ASSET,
            GlAccountStatus.ACTIVE,
            setOf(ClassificationScheme.CASH_FLOW),
        )

    private fun signed(amount: String) =
        com.finaxis.platform.accounting.application.balances.SignedBalances(
            BigDecimal(amount),
            BigDecimal(amount),
        )

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private companion object {
        val FROM: LocalDate = LocalDate.of(2027, 1, 1)
        val TO: LocalDate = LocalDate.of(2027, 12, 31)
    }
}
