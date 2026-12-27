package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningBatchTransition
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** One opening-balance batch with its line count and functional totals (#520). */
data class OpeningBatchDetail(
    val batch: OpeningBatch,
    val lineCount: Long,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
)

/**
 * The read side of the opening-balance batches (#520, ADR 0061 D4): the batch list, one batch with
 * its totals, and its lines. Each read is gated by `opening_balance.view`, checked before the first
 * store call, and each is a paged or single read at `REPEATABLE_READ` where a page has to be
 * consistent with its count. Nothing here writes, and a batch is never returned from another
 * tenant: every store call is keyed by the caller's organisation.
 */
@Service
class OpeningBatchQueryService(
    private val batches: OpeningBatchStore,
    private val lineStore: OpeningLineStore,
    private val validator: OpeningBatchValidator,
    private val permissions: AccountingPermissionGuard,
    private val snapshots: SnapshotIsolationGuard,
    private val pagination: PaginationProperties,
) {
    /** One page of the tenant's batches, newest first, optionally of one [status]. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(
        organisationId: UUID,
        actorId: UUID,
        status: OpeningBatchStatus?,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<OpeningBatch> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading opening-balance batches",
        )
        return HistoryPage(
            items = batches.list(organisationId, status, page.toLong() * size, size),
            page = page,
            pageSize = size,
            totalItems = batches.count(organisationId, status),
        )
    }

    /** One batch of the tenant with its totals, or a 404 when it is not the tenant's. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        actorId: UUID,
        batchId: UUID,
    ): OpeningBatchDetail {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        val batch = requireBatch(organisationId, batchId)
        val totals = lineStore.totals(organisationId, batchId)
        return OpeningBatchDetail(
            batch = batch,
            lineCount = totals.lineCount,
            totalDebit = totals.totalDebit,
            totalCredit = totals.totalCredit,
        )
    }

    /**
     * What submitting a draft, or approving a batch that waits, would refuse now; nothing when it
     * would pass. It locks nothing: the act judges the batch again. A batch that is past both is
     * refused.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun problems(
        organisationId: UUID,
        actorId: UUID,
        batchId: UUID,
    ): List<OpeningBatchProblem> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        val batch = requireBatch(organisationId, batchId)
        if (batch.status != OpeningBatchStatus.DRAFT) {
            requireTransition(batch.status, OpeningBatchTransition.APPROVE)
        }
        return validator.problems(batch, lineStore.linesOf(organisationId, batchId))
    }

    /** One page of a batch's lines in line-number order, or a 404 for another tenant's batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(
        organisationId: UUID,
        actorId: UUID,
        batchId: UUID,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<OpeningLine> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading opening-balance lines",
        )
        requireBatch(organisationId, batchId)
        val totals = lineStore.totals(organisationId, batchId)
        return HistoryPage(
            items = lineStore.page(organisationId, batchId, page.toLong() * size, size),
            page = page,
            pageSize = size,
            totalItems = totals.lineCount,
        )
    }

    private fun requireBatch(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningBatch =
        batches.find(organisationId, batchId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.OPENING_BATCH_NOT_FOUND,
                safeDetail = "The opening batch does not exist.",
            )
}
