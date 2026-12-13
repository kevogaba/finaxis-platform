package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TrialBalanceExportServiceTests {
    private val reports = mock<LedgerReportingService>()
    private val permissions = mock<AccountingPermissionGuard>()
    private val audit = mock<AuditService>()
    private val organisationId = uuidV7()
    private val actorId = uuidV7()

    private fun service(maxRows: Int = 2) =
        TrialBalanceExportService(
            reports,
            permissions,
            audit,
            AccountingProperties(reportExportMaxRows = maxRows),
        )

    @Test
    fun `the export permission is asked first and a refusal reads nothing`() {
        doThrow(MissingPermissionException("accounting_report.export"))
            .whenever(permissions)
            .requireTenantPermission(actorId, organisationId, "accounting_report.export")

        assertFailsWith<MissingPermissionException> {
            service().exportTrialBalance(TrialBalanceQuery(organisationId, actorId))
        }
        verifyNoInteractions(reports, audit)
    }

    @Test
    fun `a branch export asks the export permission at that branch`() {
        val branch = uuidV7()
        doThrow(MissingPermissionException("accounting_report.export"))
            .whenever(permissions)
            .requireBranchPermission(actorId, organisationId, branch, "accounting_report.export")

        assertFailsWith<MissingPermissionException> {
            service().exportTrialBalance(TrialBalanceQuery(organisationId, actorId, branch))
        }
        verify(permissions, never()).requireTenantPermission(any(), any(), any())
        verifyNoInteractions(reports, audit)
    }

    @Test
    fun `more rows than the cap is refused whole and writes one independent failure row`() {
        val query = TrialBalanceQuery(organisationId, actorId)
        doReturn(trialBalance(3)).whenever(reports).trialBalance(query)

        val refused =
            assertFailsWith<InvalidRequestException> {
                service(
                    maxRows = 2,
                ).exportTrialBalance(query)
            }

        assertEquals(PostingErrorCodes.REPORT_EXPORT_TOO_LARGE, refused.code)
        val command = argumentCaptor<AuditCommand>()
        verify(audit).recordIndependently(command.capture())
        verify(audit, never()).record(any())
        assertEquals(AccountingAuditActions.ACCOUNTING_REPORT_EXPORT, command.firstValue.action)
        assertEquals(AuditOutcome.FAILURE, command.firstValue.outcome)
        assertEquals(3, command.firstValue.metadata["lineCount"])
    }

    @Test
    fun `an export at the cap succeeds and writes one allow-listed audit row`() {
        val branch = uuidV7()
        val query = TrialBalanceQuery(organisationId, actorId, branch)
        val report = trialBalance(2, branch)
        doReturn(report).whenever(reports).trialBalance(query)

        assertEquals(report, service(maxRows = 2).exportTrialBalance(query))

        val command = argumentCaptor<AuditCommand>()
        verify(audit).record(command.capture())
        val row = command.firstValue
        assertEquals(AccountingAuditActions.ACCOUNTING_REPORT_EXPORT, row.action)
        assertEquals(branch.toString(), row.branchId)
        assertEquals(organisationId.toString(), row.resourceId)
        assertEquals(
            mapOf("fromDate" to "2027-01-01", "endDate" to "2027-01-31", "lineCount" to 2),
            row.metadata,
        )
        assertEquals(null, row.reason)
    }

    @Test
    fun `the cap is validated`() {
        assertFailsWith<IllegalArgumentException> { AccountingProperties(reportExportMaxRows = 0) }
        assertFailsWith<IllegalArgumentException> {
            AccountingProperties(reportExportMaxRows = 100_001)
        }
        assertEquals(10_000, AccountingProperties().reportExportMaxRows)
    }

    private fun trialBalance(
        rows: Int,
        branch: UUID? = null,
    ) = TrialBalance(
        functionalCurrencyCode = "KES",
        organisationId = organisationId,
        branchId = branch,
        fiscalPeriodId = null,
        fromDate = LocalDate.of(2027, 1, 1),
        toDate = LocalDate.of(2027, 1, 31),
        lines =
            (1..rows).map {
                TrialBalanceLine(
                    accountId = uuidV7(),
                    accountCode = "10$it",
                    accountName = "Account $it",
                    accountClass = AccountClass.ASSET,
                    openingSigned = BigDecimal.ZERO,
                    debitMovement = BigDecimal.ONE,
                    creditMovement = BigDecimal.ZERO,
                    closingSigned = BigDecimal.ONE,
                    accountCurrencyCode = "KES",
                    accountCurrencyOpeningSigned = BigDecimal.ZERO,
                    accountCurrencyDebitMovement = BigDecimal.ONE,
                    accountCurrencyCreditMovement = BigDecimal.ZERO,
                    accountCurrencyClosingSigned = BigDecimal.ONE,
                )
            },
        totalDebit = BigDecimal.ONE,
        totalCredit = BigDecimal.ONE,
    )
}
