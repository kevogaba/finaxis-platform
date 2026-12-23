package com.finaxis.platform.accounting.application.classification

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.ReportingLine
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * One of an account's classifications, with its line's code and labels. A replaced line is shown
 * as its successor in force; with none in force it is shown as stored.
 */
data class ClassificationView(
    val classification: AccountClassification,
    val lineCode: String,
    val labels: Map<String, String>,
    /** False when the line is not of the tenant's pack in force today. */
    val inForce: Boolean,
)

/** What the tenant's pack requires; [packBound] is false when it has none in force. */
data class ClassificationRequirementsView(
    val packBound: Boolean,
    val requiredSchemes: Set<ClassificationScheme>,
)

/** A page of one account's classifications. */
data class ListAccountClassificationsQuery(
    val organisationId: UUID,
    val accountId: UUID,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** A page of the tenant's pack's reporting lines. */
data class ListReportingLinesQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val scheme: ClassificationScheme? = null,
    val statementCode: String? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/**
 * A page of the tenant's unclassified accounts: of [scheme] whether or not the pack requires it,
 * or of the required schemes when none is given.
 */
data class ListIncompleteAccountsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val scheme: ClassificationScheme? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/**
 * Reads of the classifications and the reporting lines (#521), each under `gl_account.view`. A
 * tenant with no pack in force gets empty pages; [requirements] says so.
 */
@Service
@Suppress("LongParameterList")
class ClassificationQueryService(
    private val permissions: AccountingPermissionGuard,
    private val accounts: GlAccountStore,
    private val classifications: GlAccountClassificationStore,
    private val lines: ReportingLineStore,
    private val requirements: ClassificationRequirements,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * One page of an account's classifications, by scheme and statement code. An account holds at
     * most 50, so the page is over a short list; the page bounds still apply.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun classificationsOf(
        query: ListAccountClassificationsQuery,
    ): HistoryPage<ClassificationView> {
        val organisationId = query.organisationId
        requireView(query.actorId, organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        accounts.findById(organisationId, query.accountId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                safeDetail = "The general-ledger account does not exist.",
            )
        val all = classifications.of(organisationId, query.accountId)
        val start = (query.page.toLong() * size).coerceAtMost(all.size.toLong()).toInt()
        val rows = all.subList(start, (start + size).coerceAtMost(all.size))
        return HistoryPage(viewsOf(organisationId, rows), query.page, size, all.size.toLong())
    }

    private fun viewsOf(
        organisationId: UUID,
        rows: List<AccountClassification>,
    ): List<ClassificationView> {
        val ids = rows.map { it.reportingLineId }.toSet()
        val stored = lines.findByIds(ids)
        val pack = requirements.packOf(organisationId)
        val current = pack?.let { lines.inForceOn(ids, it.asOf) }.orEmpty()
        return rows.map { row ->
            val successor = current[row.reportingLineId]
            val line = successor ?: stored.getValue(row.reportingLineId)
            ClassificationView(
                classification = row.copy(reportingLineId = line.id),
                lineCode = line.lineCode,
                labels = line.labels,
                inForce = successor != null && successor.packId == pack?.pack?.packId,
            )
        }
    }

    /** The lines of the tenant's pack in force, by scheme, form, sort order and code. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(query: ListReportingLinesQuery): HistoryPage<ReportingLine> {
        requireView(query.actorId, query.organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        val pack =
            requirements.packOf(query.organisationId)
                ?: return HistoryPage(emptyList(), query.page, size, 0)
        val filter =
            ReportingLineFilter(pack.pack.packId, pack.asOf, query.scheme, query.statementCode)
        return HistoryPage(
            lines.list(filter, query.page.toLong() * size, size),
            query.page,
            size,
            lines.count(filter),
        )
    }

    /** What the tenant's pack requires today. */
    @Transactional(readOnly = true)
    @GatedRead
    fun requirements(
        organisationId: UUID,
        actorId: UUID,
    ): ClassificationRequirementsView {
        requireView(actorId, organisationId)
        val pack = requirements.packOf(organisationId)
        return ClassificationRequirementsView(
            packBound = pack != null,
            requiredSchemes = pack?.pack?.requiredSchemes.orEmpty(),
        )
    }

    /** The accounts that lack a line, by code. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun incomplete(query: ListIncompleteAccountsQuery): HistoryPage<IncompleteAccount> {
        requireView(query.actorId, query.organisationId)
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        stableSnapshot()
        val pack =
            requirements.packOf(query.organisationId)
                ?: return HistoryPage(emptyList(), query.page, size, 0)
        val schemes = query.scheme?.let(::setOf) ?: pack.pack.requiredSchemes
        val incomplete =
            IncompleteAccountsQuery(query.organisationId, pack.pack.packId, pack.asOf, schemes)
        return HistoryPage(
            classifications.listIncomplete(incomplete, query.page.toLong() * size, size),
            query.page,
            size,
            classifications.countIncomplete(incomplete),
        )
    }

    private fun requireView(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.GL_ACCOUNT_VIEW,
    )

    private fun stableSnapshot() =
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading account classifications",
        )
}
