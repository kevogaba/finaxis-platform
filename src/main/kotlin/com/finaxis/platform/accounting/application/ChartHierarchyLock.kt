package com.finaxis.platform.accounting.application

import java.util.UUID

/**
 * Serialises chart-of-accounts structure changes within one tenant.
 *
 * Declared here and implemented in `adapter/outbound/persistence`, like every other port this
 * package owns: the application layer states that hierarchy mutations must not interleave, and does
 * not get to know that the mechanism is a PostgreSQL advisory lock.
 *
 * Why a lock is needed at all is a property of the validation, not of the storage. A placement is
 * checked by reading the chart and then writing to it, and at READ COMMITTED those are two
 * snapshots. Two moves that each pass validation against a pre-write read can both commit - move A
 * under B while moving B under A - and the schema rejects only the one-hop case, so the multi-hop
 * cycle [com.finaxis.platform.accounting.domain.ChartHierarchyPolicy] exists to prevent is exactly
 * what survives. Since #368 a child's parent has to be `ACTIVE` too, which makes a second pair of
 * writers race: a child read the parent as `ACTIVE` while that parent's deactivation was
 * committing.
 *
 * So every writer of chart structure takes this lock **first**, before any account row lock: the
 * creation of a child, the update of an account, and the deactivation of one
 * ([com.finaxis.platform.accounting.application.GlAccountLifecycleService.deactivate]), which
 * refuses while a live child exists and must not read that answer across a child's insert.
 */
fun interface ChartHierarchyLock {
    /**
     * Blocks until no other transaction is changing [organisationId]'s chart structure.
     *
     * Held for the remainder of the caller's transaction and released at commit or rollback, so
     * there is no unlock to forget. Tenant-scoped, never global: one tenant's administrator must
     * not be able to stall another's.
     */
    fun lockChartOfAccounts(organisationId: UUID)
}
