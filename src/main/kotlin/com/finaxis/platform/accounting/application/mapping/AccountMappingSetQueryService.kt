package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The read side of account-role mapping sets (#518): every read is gated by
 * `account_mapping.view`, checked before the first store call (ADR 0030 decision 6, enforced by
 * `PermissionFreeReadRuleTests`). Listings are bounded pages read in one `REPEATABLE READ`
 * snapshot, so a page and its total describe the same rows.
 */
@Service
class AccountMappingSetQueryService(
    private val sets: AccountMappingSetStore,
    private val permissions: AccountingPermissionGuard,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /** One bounded page of the tenant's sets, in code order, optionally of one [status]. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(query: ListAccountMappingSetsQuery): HistoryPage<AccountMappingSet> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading account mapping sets",
        )
        return HistoryPage(
            items =
                sets.list(
                    query.organisationId,
                    query.status,
                    query.page.toLong() * size,
                    size,
                ),
            page = query.page,
            pageSize = size,
            totalItems = sets.count(query.organisationId, query.status),
        )
    }

    /** One set of the tenant, or a 404; gated by `account_mapping.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        setId: UUID,
        actorId: UUID,
    ): AccountMappingSet {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_VIEW,
        )
        return sets.findById(organisationId, setId) ?: throw notFound()
    }

    /**
     * One page of a set's mappings, in role order. A set holds at most as many mappings as there
     * are roles, so the page is over a short list; the page bounds still apply.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun mappings(query: AccountMappingsQuery): HistoryPage<AccountMapping> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.ACCOUNT_MAPPING_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading account mapping set mappings",
        )
        if (sets.findById(query.organisationId, query.setId) == null) {
            throw notFound()
        }
        val all = sets.findMappings(query.organisationId, query.setId)
        val start = (query.page.toLong() * size).coerceAtMost(all.size.toLong()).toInt()
        return HistoryPage(
            items = all.subList(start, (start + size).coerceAtMost(all.size)),
            page = query.page,
            pageSize = size,
            totalItems = all.size.toLong(),
        )
    }

    private fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.MAPPING_SET_NOT_FOUND,
            safeDetail = "The account mapping set does not exist.",
        )
}

/** A request for one page of the tenant's sets. [pageSize] null takes the default. */
data class ListAccountMappingSetsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val status: AccountMappingSetStatus? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** A request for one page of a set's mappings. [pageSize] null takes the default. */
data class AccountMappingsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val setId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)
