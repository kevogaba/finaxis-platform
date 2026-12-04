package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * One accepted operator rebuild of the daily-balance projection, as
 * `gl_account_daily_balance_rebuild` holds it (#387).
 *
 * [reason] is the operator's free text, and this is the one place it is kept: the
 * `daily_balance.rebuild` audit row carries only its length, because `audit_event` is read by every
 * `audit.view` holder and kept for seven years (#366). [branchId] null means the rebuild covered
 * every series of the account, as the command means it, not head office.
 */
data class DailyBalanceRebuild(
    val organisationId: UUID,
    val accountId: UUID,
    val branchId: UUID?,
    val fromDate: LocalDate,
    val reason: String,
    val seriesRebuilt: Int,
    val builtForBusinessDate: LocalDate,
    val actorId: UUID,
    val rebuiltAt: Instant,
)

/**
 * Persistence port over `gl_account_daily_balance_rebuild`, append-only (`V43` grants the
 * application `SELECT, INSERT`). Every read is tenant-scoped and bounded.
 */
interface DailyBalanceRebuildLog {
    /** Appends one rebuild's evidence; joins the rebuild's transaction. */
    fun record(rebuild: DailyBalanceRebuild)

    /** One page of an account's rebuilds, newest first. */
    fun list(
        organisationId: UUID,
        accountId: UUID,
        offset: Long,
        limit: Int,
    ): List<DailyBalanceRebuild>

    /** How many rebuilds the account has. */
    fun count(
        organisationId: UUID,
        accountId: UUID,
    ): Long
}

/** A request for one page of an account's rebuild evidence. [pageSize] null takes the default. */
data class ListDailyBalanceRebuildsQuery(
    val organisationId: UUID,
    val accountId: UUID,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/**
 * Why, by whom and over what an account's projection was rebuilt: the operator's evidence an
 * auditor reads afterwards (#387).
 *
 * Guarded by `reconciliation.view`, the view `reconciliation.run` (the rebuild's own permission) is
 * paired with and the authority the projection proofs already read under. Tenant-wide, as the
 * rebuild is. The guard is asked before the port, which is what the read-gate rule checks. The page
 * and its total are read in one `REPEATABLE READ` snapshot, as a manual journal's revisions are, so
 * a rebuild committed between the two reads cannot make them disagree.
 */
@Service
class DailyBalanceRebuildHistoryService(
    private val log: DailyBalanceRebuildLog,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /** One bounded page of the account's rebuilds, newest first, each with its reason. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(query: ListDailyBalanceRebuildsQuery): HistoryPage<DailyBalanceRebuild> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.RECONCILIATION_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a daily-balance rebuild history",
        )
        return HistoryPage(
            items =
                log.list(query.organisationId, query.accountId, query.page.toLong() * size, size),
            page = query.page,
            pageSize = size,
            totalItems = log.count(query.organisationId, query.accountId),
        )
    }
}
