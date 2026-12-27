package com.finaxis.platform.deposits

import java.util.UUID

/** Where a caller holds a permission: the whole tenant, or exactly some branches. */
sealed interface DepositBranchVisibility {
    /** The branch ids a query is restricted to, or null for every branch. */
    val restriction: Set<UUID>?

    /** Whether [branchId] is visible. */
    fun covers(branchId: UUID): Boolean = restriction?.contains(branchId) ?: true

    /** A tenant-wide grant. */
    data object TenantWide : DepositBranchVisibility {
        override val restriction: Set<UUID>? = null
    }

    /** Branch-scope grants only: exactly [branchIds], all `ACTIVE`; empty when held nowhere. */
    data class Branches(
        val branchIds: Set<UUID>,
    ) : DepositBranchVisibility {
        override val restriction: Set<UUID> = branchIds
    }
}
