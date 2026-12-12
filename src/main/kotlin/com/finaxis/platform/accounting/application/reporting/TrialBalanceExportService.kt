package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * The bounded trial-balance export (ADR 0051, owner decision Q4): the same report the JSON route
 * serves, authorised by its own permission, `accounting_report.export`, which
 * `accounting_report.view` does not imply.
 *
 * ## Order
 *
 * The export permission is checked **first**, before any lookup, branch-aware exactly as the
 * report's view check is: with a `branch_id` the caller needs it at that branch (asked before the
 * branch is looked up, so a branch-scoped caller gets one 403 for an unknown branch and for one it
 * may not see), without one tenant-wide. The permission guard adds the views the catalogue pairs
 * with it. Only then is the report built, by [LedgerReportingService.trialBalance], so the window
 * rules, the snapshot and the balanced proof are the report's own and cannot differ.
 *
 * ## Bounded, never truncated
 *
 * A trial balance with more rows than `finaxis.accounting.report-export-max-rows` is refused with
 * 400 `accounting.report_export_too_large` before any body exists, so a client never receives a
 * partial file. A permission or scope refusal writes no audit row, as no accounting read does; an
 * over-cap refusal writes one `FAILURE` row, independently so the 400 cannot drop it, and a file
 * that was produced writes one success row. The cap bounds the file, not the report read.
 *
 * Deliberately not `@Transactional`: the report reads in its own `REPEATABLE_READ` transaction and
 * the audit row is a separate write after it.
 */
@Service
class TrialBalanceExportService(
    private val reports: LedgerReportingService,
    private val permissions: AccountingPermissionGuard,
    private val auditService: AuditService,
    private val properties: AccountingProperties,
) {
    /**
     * The trial balance to write out, once the caller holds the export permission and the report
     * fits the cap, with one audit row recording it (scope and row count, never a cell).
     */
    @GatedRead
    fun exportTrialBalance(query: TrialBalanceQuery): TrialBalance {
        requireExportPermission(query.actorId, query.organisationId, query.branchId)
        val trialBalance = reports.trialBalance(query)
        val facts =
            mapOf(
                AccountingAuditCommands.FROM_DATE to trialBalance.fromDate.toString(),
                AccountingAuditCommands.END_DATE to trialBalance.toDate.toString(),
                AccountingAuditCommands.LINE_COUNT to trialBalance.lines.size,
            )
        val resourceId = trialBalance.fiscalPeriodId ?: query.organisationId
        if (trialBalance.lines.size > properties.reportExportMaxRows) {
            // Independently, so the 400 below cannot take the row with it (as audit.export does).
            auditService.recordIndependently(
                AccountingAuditCommands.failure(
                    actorId = query.actorId,
                    organisationId = query.organisationId,
                    branchId = query.branchId,
                    action = AccountingAuditActions.ACCOUNTING_REPORT_EXPORT,
                    resourceType = RESOURCE_TYPE,
                    resourceId = resourceId,
                    severity = AuditSeverity.MEDIUM,
                    facts = facts,
                ),
            )
            throw InvalidRequestException(
                PostingErrorCodes.REPORT_EXPORT_TOO_LARGE,
                "Too many accounts for one export. Name a branch to export fewer.",
            )
        }
        auditService.record(
            AccountingAuditCommands.success(
                actorId = query.actorId,
                organisationId = query.organisationId,
                branchId = query.branchId,
                action = AccountingAuditActions.ACCOUNTING_REPORT_EXPORT,
                resourceType = RESOURCE_TYPE,
                resourceId = resourceId,
                severity = AuditSeverity.MEDIUM,
                facts = facts,
            ),
        )
        return trialBalance
    }

    private fun requireExportPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID?,
    ) {
        if (branchId == null) {
            permissions.requireTenantPermission(
                actorId,
                organisationId,
                AccountingPermissions.ACCOUNTING_REPORT_EXPORT,
            )
        } else {
            permissions.requireBranchPermission(
                actorId,
                organisationId,
                branchId,
                AccountingPermissions.ACCOUNTING_REPORT_EXPORT,
            )
        }
    }

    private companion object {
        const val RESOURCE_TYPE = "TRIAL_BALANCE"
    }
}
