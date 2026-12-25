package com.finaxis.platform.accounting

import com.finaxis.platform.common.application.MissingPermissionException
import java.util.UUID

/**
 * Accounting-owned port for permission-code authorization, implemented by the identity module.
 *
 * Declared here rather than reusing [com.finaxis.platform.lifecycle.PermissionGuard] because
 * accounting must not depend on lifecycle: lifecycle already depends on accounting for
 * [AccountingBusinessDateLookup], and the reverse edge would be a module cycle. Mirrors the
 * existing inversion where lifecycle declares its permission port and identity supplies the
 * adapter.
 *
 * As on the lifecycle port, every check also requires the view permissions the catalogue pairs
 * with a mutation code, at the same scope (ADR 0030 decision 4), and a refusal is a
 * [MissingPermissionException] naming the first missing
 * code. A caller names only the mutation code.
 */
interface AccountingPermissionGuard {
    /**
     * Requires [actorId] to hold [permissionCode] in the tenant scope of [organisationId], throwing
     * a forbidden-operation failure when the permission is absent.
     */
    fun requireTenantPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )

    /**
     * Those of [permissionCodes] for which [requireTenantPermission] would pass, for a read that
     * spans several kinds of record. The identity module answers it from one read.
     */
    fun heldTenantPermissions(
        actorId: UUID,
        organisationId: UUID,
        permissionCodes: Set<String>,
    ): Set<String> =
        permissionCodes
            .filter { code ->
                try {
                    requireTenantPermission(actorId, organisationId, code)
                    true
                } catch (_: MissingPermissionException) {
                    false
                }
            }.toSet()

    /**
     * Requires [actorId] to hold a **break-glass** [permissionCode] in the tenant scope of
     * [organisationId], with no system-actor exemption.
     *
     * Distinct from [requireTenantPermission] because the platform's ordinary permission check
     * short-circuits to allow for the system-actor sentinels, which is deliberate for background
     * provisioning but wrong for a ledger control: a batch job would exercise prior-period posting
     * authority that no principal holds, and a tenant administrator who revoked that permission
     * could neither observe nor prevent it. Accounting therefore fails closed here, and a batch
     * that legitimately needs the authority is given a real service identity holding the code.
     */
    fun requireBreakGlassPermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    )

    /**
     * Requires [actorId] to hold [permissionCode] for [branchId] within [organisationId], throwing
     * a forbidden-operation failure when the permission is absent.
     *
     * The check is branch visibility: a tenant-wide grant satisfies it for any [branchId], and a
     * branch-scope grant satisfies it only for its own branch while that branch is `ACTIVE`
     * (#242). It does not prove [branchId] belongs to [organisationId], so a route that takes a
     * branch from a caller calls this before the tenant lookup's `branchBelongsTo`, which gives
     * a branch-scoped caller the same 403 for an unknown branch as for one it may not see
     * (ADR 0030 point 5, ADR 0051 decision 9). The journal reads of issue #52 (the search with a
     * `branch_id`, and detail, by-number and lineage at the journal's own branch, through
     * `JournalAccess`) call it, and so do the report services' `requireReportView`. Detail,
     * by-number and lineage ask [branchVisibility] instead and restrict the lookup to it.
     */
    fun requireBranchPermission(
        actorId: UUID,
        organisationId: UUID,
        branchId: UUID,
        permissionCode: String,
    )

    /**
     * Answers where [actorId] holds the view permission [permissionCode] in [organisationId]:
     * [AccountingBranchVisibility.TenantWide] for a tenant-wide grant, otherwise the set of
     * `ACTIVE` branch ids carrying a branch-scope grant, empty when the actor holds the code
     * nowhere (also for an inactive membership or a direct deny). The same rule as
     * [requireBranchPermission], projected over every branch, so a target-aware read decides from
     * the grants alone and restricts its query to the answer (ADR 0030 point 5, ADR 0051
     * decision 9). Only a view code is asked; a mutation is checked at its target branch.
     */
    fun branchVisibility(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ): AccountingBranchVisibility
}

/** Where a caller holds a view permission: the whole tenant, or exactly some branches. */
sealed interface AccountingBranchVisibility {
    /** A tenant-wide grant: every branch of the organisation, and a branchless row, is visible. */
    data object TenantWide : AccountingBranchVisibility

    /** Branch-scope grants only: exactly [branchIds] (all `ACTIVE`) are visible, none if empty. */
    data class Branches(
        val branchIds: Set<UUID>,
    ) : AccountingBranchVisibility
}
