package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The read side of surplus appropriations, gated by `appropriation.view` (#524). */
@Service
class AppropriationQueryService(
    private val appropriations: SurplusAppropriationStore,
    private val permissions: AccountingPermissionGuard,
    private val validator: AppropriationValidator,
    private val snapshots: SnapshotIsolationGuard,
    private val pagination: PaginationProperties,
) {
    /** One page of the tenant's appropriations, newest first, without their lines. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(
        organisationId: UUID,
        actorId: UUID,
        status: AppropriationStatus?,
        page: Int,
        pageSize: Int?,
    ): HistoryPage<SurplusAppropriation> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.APPROPRIATION_VIEW,
        )
        val size = HistoryPage.requireBounded(page, pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading surplus appropriations",
        )
        return HistoryPage(
            items = appropriations.list(organisationId, status, page.toLong() * size, size),
            page = page,
            pageSize = size,
            totalItems = appropriations.count(organisationId, status),
        )
    }

    /** One appropriation of the tenant with its lines, or a 404. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun get(
        organisationId: UUID,
        actorId: UUID,
        appropriationId: UUID,
    ): SurplusAppropriation {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.APPROPRIATION_VIEW,
        )
        return appropriations.find(organisationId, appropriationId)
            ?: throw appropriationNotFound()
    }

    /**
     * What [appropriation], which the caller has read, is measured against before it is posted;
     * null once it is posted or cancelled, when the figures would describe another day.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun limits(
        actorId: UUID,
        appropriation: SurplusAppropriation,
    ): AppropriationLimits? {
        permissions.requireTenantPermission(
            actorId,
            appropriation.organisationId,
            AccountingPermissions.APPROPRIATION_VIEW,
        )
        return appropriation.takeIf { it.status in OPEN }?.let(validator::limitsOf)
    }

    private companion object {
        val OPEN = setOf(AppropriationStatus.DRAFT, AppropriationStatus.PENDING_APPROVAL)
    }
}
