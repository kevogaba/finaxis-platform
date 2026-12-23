package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.classification.ReportingLineFilter
import com.finaxis.platform.accounting.application.classification.ReportingLineStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/** Which reporting lines of a pack a platform reader asks for; [asOf] is today when null. */
data class PlatformReportingLineQuery(
    val packId: UUID,
    val scheme: ClassificationScheme? = null,
    val statementCode: String? = null,
    val asOf: LocalDate? = null,
)

/**
 * The platform's reads of the global reference data a pack carries: chart templates, their
 * accounts and the reporting lines (#523). Writes are migrations only. The authority is
 * `regulatory`'s `regulatory_pack.view`, held in the platform organisation.
 */
@Service
@Suppress("LongParameterList")
class PlatformChartTemplateQueryService(
    private val permissions: AccountingPermissionGuard,
    private val templates: ChartTemplateStore,
    private val lines: ReportingLineStore,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
    private val clock: Clock,
) {
    /** Every template matching [filter]. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun templates(
        actorId: UUID,
        filter: ChartTemplateFilter,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<ChartTemplate> {
        requireView(actorId)
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        stableSnapshot()
        return HistoryPage(
            templates.list(filter, page.toLong() * size, size),
            page,
            size,
            templates.count(filter),
        )
    }

    /** One template. */
    @Transactional(readOnly = true)
    @GatedRead
    fun template(
        actorId: UUID,
        templateId: UUID,
    ): ChartTemplate {
        requireView(actorId)
        return find(templateId)
    }

    /** A page of a template's accounts, with every language. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun accounts(
        actorId: UUID,
        templateId: UUID,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<ChartTemplateAccount> {
        requireView(actorId)
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        stableSnapshot()
        find(templateId)
        return HistoryPage(
            templates.accountPage(templateId, page.toLong() * size, size),
            page,
            size,
            templates.accountCount(templateId),
        )
    }

    /** A page of a pack's reporting lines in force on a date. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun reportingLines(
        actorId: UUID,
        query: PlatformReportingLineQuery,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<ReportingLine> {
        requireView(actorId)
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        stableSnapshot()
        val filter =
            ReportingLineFilter(
                query.packId,
                query.asOf ?: LocalDate.now(clock),
                query.scheme,
                query.statementCode,
            )
        return HistoryPage(
            lines.list(filter, page.toLong() * size, size),
            page,
            size,
            lines.count(filter),
        )
    }

    private fun find(templateId: UUID): ChartTemplate =
        templates.find(templateId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.CHART_TEMPLATE_NOT_FOUND,
                safeDetail = "The chart template does not exist.",
            )

    private fun requireView(actorId: UUID) =
        permissions.requireTenantPermission(actorId, PlatformOrganisation.ID, PACK_VIEW)

    private fun stableSnapshot() =
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading chart templates",
        )

    private companion object {
        /** `regulatory`'s code (`V59`), so not one of the accounting permissions. */
        const val PACK_VIEW = "regulatory_pack.view"
    }
}
