package com.finaxis.platform.lifecycle.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.application.shownTo
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.web.api.ApiPage
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.common.web.api.requireValidSort
import com.finaxis.platform.lifecycle.BranchVisibility
import com.finaxis.platform.lifecycle.FoundationCaller
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Application service for executing lifecycle read-side queries. Enforces tenant scope boundaries,
 * evaluates permissions, and canonicalizes sorting and pagination parameters.
 */
@Service
class FoundationQueryService(
    private val store: FoundationQueryStore,
    private val permissionGuard: PermissionGuard,
    private val bindings: TenantRegulatoryBindings,
) {
    /**
     * Retrieves detailed tenant metadata by id, validating caller context and permissions. The
     * initial-administrator bootstrap status is part of the detail, read with the tenant row, so
     * a web adapter never reaches the bootstrap store itself. It is also the read-back of every
     * platform tenant mutation, at `tenant.view` in the platform organisation.
     */
    @GatedRead
    fun getTenant(
        id: UUID,
        caller: FoundationCaller,
    ): TenantDetail {
        when (caller) {
            is TenantCaller -> {
                if (caller.activeOrganisationId != id) {
                    throw ResourceNotFoundException(safeDetail = "Tenant not found: $id")
                }
                permissionGuard.requireTenantPermission(caller.actorId, id, "tenant.view")
            }

            is PlatformCaller -> {
                permissionGuard.requirePlatformPermission(caller.actorId, "tenant.view")
            }
        }
        return store
            .findTenantById(id)
            ?.withMakersFor(caller)
            ?.withAdministratorDraftFor(caller)
            ?.let { it.copy(regulatoryPackCode = bindings.packCodeOf(id, it.currentBusinessDate)) }
            ?: throw ResourceNotFoundException(safeDetail = "Tenant not found: $id")
    }

    /**
     * The administrator draft is personal data (email, username, phone), so it is shown to a
     * platform caller who may amend the draft, and only while the tenant is a draft: the people
     * who would pre-fill the amend form. Everyone else gets `null`, and no permission is named.
     */
    private fun TenantDetail.withAdministratorDraftFor(caller: FoundationCaller): TenantDetail =
        if (caller is PlatformCaller &&
            status == DRAFT_STATUS &&
            mayAmendDrafts(caller.actorId)
        ) {
            this
        } else {
            copy(administratorDraft = null)
        }

    private fun mayAmendDrafts(actorId: UUID): Boolean =
        try {
            permissionGuard.requirePlatformPermission(actorId, "tenant.update_draft")
            true
        } catch (_: MissingPermissionException) {
            false
        }

    /** Searches tenant summaries, restricting results to caller's tenant scope if restricted. */
    @GatedRead
    fun searchTenants(
        filter: TenantFilter,
        caller: FoundationCaller,
    ): ApiPage<TenantSummary> {
        requireValidPage(filter.page, filter.size)
        requireValidSort(filter.sortBy, filter.sortDir, allowedTenantSorts)
        val scopedFilter =
            when (caller) {
                is TenantCaller -> {
                    permissionGuard.requireTenantPermission(
                        caller.actorId,
                        caller.activeOrganisationId,
                        "tenant.view",
                    )
                    filter.copy(q = null, status = null, country = null)
                }

                is PlatformCaller -> {
                    permissionGuard.requirePlatformPermission(caller.actorId, "tenant.view")
                    filter
                }
            }
        val orgId = if (caller is TenantCaller) caller.activeOrganisationId else null
        val page = store.searchTenants(scopedFilter, orgId)
        // A count is shown only to a caller who may list the rows it counts, tenant-wide.
        val showBranches = holdsEverywhere(caller, orgId, "branch.view")
        val showUsers = holdsEverywhere(caller, orgId, "user.view")
        return page.copy(
            items =
                page.items.map {
                    it
                        .copy(
                            activeBranchCount = it.activeBranchCount.takeIf { showBranches },
                            activeUserCount = it.activeUserCount.takeIf { showUsers },
                        ).withMakersFor(caller)
                },
        )
    }

    /**
     * Retrieves detailed branch metadata by id, validating caller context and permissions. A
     * tenant caller needs `branch.view` tenant-wide or on that branch (ADR 0030, decision 5), so a
     * branch-scoped holder asking for another branch or an unknown id gets 403, while a
     * tenant-wide holder gets 404 for an unknown id: there is no existence oracle.
     */
    @GatedRead
    fun getBranch(
        organisationId: UUID,
        id: UUID,
        caller: FoundationCaller,
    ): BranchDetail {
        verifyTenantScope(organisationId, caller)
        when (caller) {
            is TenantCaller -> {
                permissionGuard.requireBranchPermission(
                    caller.actorId,
                    organisationId,
                    id,
                    "branch.view",
                )
            }

            is PlatformCaller -> {
                permissionGuard.requirePlatformPermission(caller.actorId, "branch.view")
            }
        }
        return store.findBranchById(organisationId, id)?.withMakersFor(caller)
            ?: throw ResourceNotFoundException(safeDetail = "Branch not found: $id")
    }

    /**
     * Searches branches within an organisation, validating caller context and permissions. A
     * tenant caller sees the branches it holds `branch.view` on (every branch for a tenant-wide
     * grant), restricted in the store query so pages and totals are exact; a caller holding it
     * nowhere gets 403.
     */
    @GatedRead
    fun searchBranches(
        organisationId: UUID,
        filter: BranchFilter,
        caller: FoundationCaller,
    ): ApiPage<BranchSummary> {
        verifyTenantScope(organisationId, caller)
        requireValidPage(filter.page, filter.size)
        requireValidSort(filter.sortBy, filter.sortDir, allowedBranchSorts)
        val visibleBranchIds =
            when (caller) {
                is TenantCaller -> {
                    permissionGuard
                        .branchVisibility(caller.actorId, organisationId, "branch.view")
                        .requireListRestriction()
                }

                is PlatformCaller -> {
                    permissionGuard.requirePlatformPermission(caller.actorId, "branch.view")
                    null
                }
            }
        val page = store.searchBranches(organisationId, filter, visibleBranchIds)
        // A branch's user count is shown only where the caller may list its assignments.
        val assignments = assignmentVisibility(caller, organisationId)
        return page.copy(
            items =
                page.items.map { branch ->
                    branch
                        .copy(
                            activeUserCount =
                                branch.activeUserCount.takeIf { assignments.canSee(branch.id) },
                        ).withMakersFor(caller)
                },
        )
    }

    private fun assignmentVisibility(
        caller: FoundationCaller,
        organisationId: UUID,
    ): BranchVisibility =
        when (caller) {
            is TenantCaller -> {
                permissionGuard.branchVisibility(
                    caller.actorId,
                    organisationId,
                    "branch_assignment.view",
                )
            }

            is PlatformCaller -> {
                permissionGuard.branchVisibility(
                    caller.actorId,
                    PlatformOrganisation.ID,
                    "branch_assignment.view",
                )
            }
        }

    /**
     * True when the caller holds the view [permissionCode] tenant-wide: in its own organisation,
     * or, for a platform caller, in the platform organisation.
     */
    private fun holdsEverywhere(
        caller: FoundationCaller,
        tenantOrganisationId: UUID?,
        permissionCode: String,
    ): Boolean {
        val organisationId =
            when (caller) {
                is TenantCaller -> requireNotNull(tenantOrganisationId)
                is PlatformCaller -> PlatformOrganisation.ID
            }
        return permissionGuard.branchVisibility(caller.actorId, organisationId, permissionCode) is
            BranchVisibility.AllBranches
    }

    /** Retrieves detailed business date history metadata by id, validating caller context. */
    @GatedRead
    fun getBusinessDateHistory(
        organisationId: UUID,
        id: UUID,
        caller: FoundationCaller,
    ): BusinessDateHistoryDetail {
        verifyTenantScope(organisationId, caller)
        when (caller) {
            is TenantCaller -> {
                permissionGuard.requireTenantPermission(
                    caller.actorId,
                    organisationId,
                    "business_date.view",
                )
            }

            is PlatformCaller -> {
                permissionGuard.requirePlatformPermission(caller.actorId, "business_date.view")
            }
        }
        return store.findBusinessDateHistoryById(organisationId, id)
            ?: throw ResourceNotFoundException(
                safeDetail = "Business date history record not found: $id",
            )
    }

    /** Lists business date history events for an organisation, validating caller context. */
    @GatedRead
    fun listBusinessDateHistory(
        organisationId: UUID,
        filter: BusinessDateHistoryFilter,
        caller: FoundationCaller,
    ): ApiPage<BusinessDateHistorySummary> {
        verifyTenantScope(organisationId, caller)
        requireValidPage(filter.page, filter.size)
        when (caller) {
            is TenantCaller -> {
                permissionGuard.requireTenantPermission(
                    caller.actorId,
                    organisationId,
                    "business_date.view",
                )
            }

            is PlatformCaller -> {
                permissionGuard.requirePlatformPermission(caller.actorId, "business_date.view")
            }
        }
        return store.listBusinessDateHistory(organisationId, filter)
    }

    private fun verifyTenantScope(
        organisationId: UUID,
        caller: FoundationCaller,
    ) {
        if (caller is TenantCaller && caller.activeOrganisationId != organisationId) {
            throw ResourceNotFoundException(safeDetail = "Organisation not found: $organisationId")
        }
    }

    private companion object {
        val allowedTenantSorts = setOf("tenantCode", "displayName", "countryCode", "createdAt")
        val allowedBranchSorts =
            setOf("branchCode", "branchName", "branchType", "status", "createdAt")
        const val DRAFT_STATUS = "DRAFT"
    }
}

// A maker is shown to a tenant caller only when they belong to the tenant, so a platform operator
// who acted for it is not named to its own users; a platform caller sees every maker. A tenant's
// requester and submitter are platform users, so a tenant caller never sees them.
private fun TenantSummary.withMakersFor(caller: FoundationCaller) =
    copy(
        requestedBy = requestedBy.shownTo(caller is PlatformCaller),
        submittedBy = submittedBy.shownTo(caller is PlatformCaller),
    )

private fun TenantDetail.withMakersFor(caller: FoundationCaller) =
    copy(
        requestedBy = requestedBy.shownTo(caller is PlatformCaller),
        submittedBy = submittedBy.shownTo(caller is PlatformCaller),
    )

private fun BranchSummary.withMakersFor(caller: FoundationCaller) =
    copy(
        createdBy = createdBy.shownTo(caller is PlatformCaller),
        submittedBy = submittedBy.shownTo(caller is PlatformCaller),
    )

private fun BranchDetail.withMakersFor(caller: FoundationCaller) =
    copy(
        createdBy = createdBy.shownTo(caller is PlatformCaller),
        submittedBy = submittedBy.shownTo(caller is PlatformCaller),
    )
