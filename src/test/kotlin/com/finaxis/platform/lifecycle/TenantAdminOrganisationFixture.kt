package com.finaxis.platform.lifecycle

import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.ROLE_PERMISSION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.application.ApproveOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.CreateOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.SubmitOrganisationForApprovalCommand
import org.jooq.DSLContext
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Shared integration-test fixture: provisions an ACTIVE organisation through the real
 * provisioning saga, then grants an actor the TENANT_ADMIN role directly via jOOQ so
 * permission-gated application services can be called successfully in tests with no
 * HTTP/controller layer in front of them.
 */
class TenantAdminOrganisationFixture(
    private val organisationProvisioningService: OrganisationProvisioningService,
    private val dsl: DSLContext,
) {
    /**
     * Creates an ACTIVE organisation in [market] (Kenya unless told otherwise) and grants [actorId]
     * its TENANT_ADMIN role.
     */
    fun createActiveOrganisation(
        labelPrefix: String,
        actorId: UUID,
        market: TenantMarket = TenantMarket.KENYA,
    ): UUID {
        val organisationId = provisionActiveOrganisation(labelPrefix, market)
        grantTenantAdmin(organisationId, actorId)
        return organisationId
    }

    /**
     * Creates an ACTIVE organisation in which [actorId] is a plain member holding
     * [permissionCodes] (plus the views they imply, ADR 0030) and NOT the TENANT_ADMIN role.
     * Since V23 that role holds every tenant-scope code, break-glass included, so a test that
     * must prove the absence of a code (a backdated posting refused for want of
     * `journal.post_prior_period`, a revocation that leaves the actor without it) cannot use
     * [createActiveOrganisation].
     */
    fun createActiveOrganisationWithMember(
        labelPrefix: String,
        actorId: UUID,
        vararg permissionCodes: String,
    ): UUID {
        val organisationId = provisionActiveOrganisation(labelPrefix, TenantMarket.KENYA)
        grantTenantPermissionsWithViews(organisationId, actorId, *permissionCodes)
        return organisationId
    }

    private fun provisionActiveOrganisation(
        labelPrefix: String,
        market: TenantMarket,
    ): UUID {
        // The service authorises its own use cases (ADR 0030, step 6), so provisioning is done by
        // two real platform operators: a maker, and a distinct checker (maker-checker).
        val maker = createPlatformOperator("$labelPrefix-maker")
        val checker = createPlatformOperator("$labelPrefix-checker")
        return withRequestContext {
            val organisationId =
                organisationProvisioningService
                    .createDraft(
                        CreateOrganisationDraftCommand(
                            packCode = market.packCode,
                            tenantCode = "$labelPrefix-${uuidV7()}",
                            displayName = "$labelPrefix Organisation",
                            legalName = "$labelPrefix Organisation Limited",
                            registrationNumber = "${labelPrefix.uppercase()}-${uuidV7()}",
                            countryCode = market.countryCode,
                            baseCurrencyCode = market.currencyCode,
                            timezone = market.timezone,
                            requestedBy = maker,
                        ),
                    ).organisationId
            organisationProvisioningService.submitForApproval(
                SubmitOrganisationForApprovalCommand(organisationId, actorId = maker),
            )
            organisationProvisioningService.approveProvisioning(
                ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
            )
            organisationId
        }
    }

    /**
     * Creates a fresh active user holding the platform organisation's PLATFORM_SUPER_ADMIN role
     * and returns its id: the acting platform operator for a direct call to a service that
     * authorises its own use case. Calls made with it need [withRequestContext].
     */
    fun createPlatformOperator(label: String = "operator"): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@platform-operator.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        grantPlatformSuperAdmin(id)
        return id
    }

    /** Grants [actorId] the org's TENANT_ADMIN role via a real membership + role assignment. */
    fun grantTenantAdmin(
        organisationId: UUID,
        actorId: UUID,
    ) {
        grantRole(
            organisationId = organisationId,
            actorId = actorId,
            roleCode = "TENANT_ADMIN",
            missingRoleMessage = "TENANT_ADMIN role was not provisioned for the organisation.",
        )
    }

    /**
     * Grants [actorId] a seeded role of [organisationId] by [roleCode] (for example
     * `TENANT_AUDITOR`), exactly as provisioning seeded it, so a test can prove what that bundle
     * does and does not allow.
     */
    fun grantSeededTenantRole(
        organisationId: UUID,
        actorId: UUID,
        roleCode: String,
    ) {
        grantRole(
            organisationId = organisationId,
            actorId = actorId,
            roleCode = roleCode,
            missingRoleMessage = "$roleCode was not provisioned for the organisation.",
        )
    }

    /** Grants [actorId] the platform org's PLATFORM_SUPER_ADMIN role. */
    fun grantPlatformSuperAdmin(actorId: UUID) {
        grantRole(
            organisationId = PlatformOrganisation.ID,
            actorId = actorId,
            roleCode = "PLATFORM_SUPER_ADMIN",
            missingRoleMessage = "PLATFORM_SUPER_ADMIN role was not seeded for the platform org.",
        )
    }

    /** Grants [actorId] the platform org's read-only PLATFORM_SUPPORT role. */
    fun grantPlatformSupport(actorId: UUID) {
        grantRole(
            organisationId = PlatformOrganisation.ID,
            actorId = actorId,
            roleCode = "PLATFORM_SUPPORT",
            missingRoleMessage = "PLATFORM_SUPPORT role was not seeded for the platform org.",
        )
    }

    /**
     * Grants [actorId] a dedicated platform role holding [permissionCodes] **and every view the
     * catalogue pairs with a mutation among them** (ADR 0030) and nothing else, so a test can
     * prove a route works with its advertised permission and the view it implies.
     */
    fun grantPlatformPermissionsWithViews(
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        PlatformOrganisation.ID,
        actorId,
        NarrowRole("PLATFORM_NARROW", permissionCodes),
    )

    /**
     * Grants [actorId] a dedicated role in [organisationId] holding [permissionCodes] and the
     * views they imply (ADR 0030) and nothing else, so a test can prove a tenant route refuses a
     * member who lacks its permission.
     */
    fun grantTenantPermissionsWithViews(
        organisationId: UUID,
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        organisationId,
        actorId,
        NarrowRole("TENANT_NARROW", permissionCodes),
    )

    /**
     * Grants [actorId] a dedicated role holding [permissionCodes] and the views they imply,
     * assigned at BRANCH scope on [branchId] only, so a test can prove a route works for a
     * branch-scoped maker who holds nothing tenant-wide.
     */
    fun grantBranchPermissionsWithViews(
        organisationId: UUID,
        branchId: UUID,
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        organisationId,
        actorId,
        NarrowRole("BRANCH_NARROW", permissionCodes, branchId),
    )

    /**
     * As [grantPlatformPermissionsWithViews] but with **exactly** [permissionCodes]: no view is
     * added, so a test can prove a mutation without its view is refused with the named 403.
     */
    fun grantPlatformPermissionsExactly(
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        PlatformOrganisation.ID,
        actorId,
        NarrowRole("PLATFORM_EXACT", permissionCodes, withViews = false),
    )

    /** As [grantTenantPermissionsWithViews] but with **exactly** [permissionCodes]: no views. */
    fun grantTenantPermissionsExactly(
        organisationId: UUID,
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        organisationId,
        actorId,
        NarrowRole("TENANT_EXACT", permissionCodes, withViews = false),
    )

    /** As [grantBranchPermissionsWithViews] but with **exactly** [permissionCodes]: no views. */
    fun grantBranchPermissionsExactly(
        organisationId: UUID,
        branchId: UUID,
        actorId: UUID,
        vararg permissionCodes: String,
    ) = grantPermissionsWithViews(
        organisationId,
        actorId,
        NarrowRole("BRANCH_EXACT", permissionCodes, branchId, withViews = false),
    )

    /** The dedicated role [grantPermissionsWithViews] creates: its code prefix and grants. */
    private class NarrowRole(
        val codePrefix: String,
        val requestedCodes: Array<out String>,
        val branchId: UUID? = null,
        val withViews: Boolean = true,
    )

    private fun grantPermissionsWithViews(
        organisationId: UUID,
        actorId: UUID,
        role: NarrowRole,
    ) {
        val branchId = role.branchId
        val permissionCodes =
            if (role.withViews) {
                ViewCoupledGrants.withRequiredViews(dsl, *role.requestedCodes)
            } else {
                role.requestedCodes.toSet()
            }
        val now = OffsetDateTime.now()
        val roleId =
            requireNotNull(
                dsl
                    .insertInto(ROLE)
                    .set(ROLE.ORGANISATION_ID, organisationId)
                    .set(ROLE.ROLE_CODE, "${role.codePrefix}_${uuidV7()}")
                    .set(ROLE.ROLE_NAME, "Narrow test role")
                    .set(ROLE.SYSTEM_ROLE, false)
                    .set(ROLE.STATUS, "ACTIVE")
                    .set(ROLE.CREATED_AT, now)
                    .set(ROLE.CREATED_BY, SystemActor.ID)
                    .set(ROLE.UPDATED_AT, now)
                    .set(ROLE.UPDATED_BY, SystemActor.ID)
                    .returning(ROLE.ID)
                    .fetchOne()
                    ?.id,
            )
        permissionCodes.forEach { code ->
            val permissionId =
                requireNotNull(
                    dsl
                        .select(PERMISSION.ID)
                        .from(PERMISSION)
                        .where(PERMISSION.PERMISSION_CODE.eq(code))
                        .fetchOne(PERMISSION.ID),
                ) { "$code must exist in the seeded catalogue" }
            dsl
                .insertInto(ROLE_PERMISSION)
                .set(ROLE_PERMISSION.ORGANISATION_ID, organisationId)
                .set(ROLE_PERMISSION.ROLE_ID, roleId)
                .set(ROLE_PERMISSION.PERMISSION_ID, permissionId)
                .set(ROLE_PERMISSION.GRANTED_AT, now)
                .set(ROLE_PERMISSION.GRANTED_BY, SystemActor.ID)
                .set(ROLE_PERMISSION.CREATED_AT, now)
                .set(ROLE_PERMISSION.CREATED_BY, SystemActor.ID)
                .set(ROLE_PERMISSION.UPDATED_AT, now)
                .set(ROLE_PERMISSION.UPDATED_BY, SystemActor.ID)
                .execute()
        }
        assignRole(organisationId, actorId, roleId, branchId)
    }

    private fun grantRole(
        organisationId: UUID,
        actorId: UUID,
        roleCode: String,
        missingRoleMessage: String,
    ) {
        val roleId =
            requireNotNull(
                dsl
                    .select(ROLE.ID)
                    .from(ROLE)
                    .where(ROLE.ORGANISATION_ID.eq(organisationId))
                    .and(ROLE.ROLE_CODE.eq(roleCode))
                    .fetchOne(ROLE.ID),
            ) { missingRoleMessage }
        assignRole(organisationId, actorId, roleId)
    }

    private fun assignRole(
        organisationId: UUID,
        actorId: UUID,
        roleId: UUID,
        branchId: UUID? = null,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ID, uuidV7())
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, organisationId)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, actorId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, "ACTIVE")
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                TestMemberNumbers.next(dsl, organisationId),
            ).set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, "ADMIN")
            // As the real bootstrap does: the first administrator is created by the system actor.
            .set(USER_ORGANISATION_MEMBERSHIP.CREATED_BY, SystemActor.ID)
            .set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            // A second grant to one actor (a role at another branch) reuses the membership; the
            // conflict target is the (organisation, user) key, so no other violation is swallowed.
            .onConflict(
                USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID,
                USER_ORGANISATION_MEMBERSHIP.USER_ID,
            ).doNothing()
            .execute()
        val membershipStatus =
            dsl
                .select(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS)
                .from(USER_ORGANISATION_MEMBERSHIP)
                .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisationId))
                .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(actorId))
                .fetchOne(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS)
        // A reused membership must be a live one, or the grant would silently confer nothing.
        check(membershipStatus == "ACTIVE") {
            "Membership of $actorId in $organisationId is $membershipStatus, not ACTIVE"
        }
        dsl
            .insertInto(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.ID, uuidV7())
            .set(USER_ROLE_ASSIGNMENT.ORGANISATION_ID, organisationId)
            .set(USER_ROLE_ASSIGNMENT.USER_ID, actorId)
            .set(USER_ROLE_ASSIGNMENT.ROLE_ID, roleId)
            .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, if (branchId == null) "TENANT" else "BRANCH")
            .set(USER_ROLE_ASSIGNMENT.BRANCH_ID, branchId)
            .set(USER_ROLE_ASSIGNMENT.STATUS, "ACTIVE")
            .set(USER_ROLE_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.CREATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .execute()
    }
}

/**
 * Binds a mock request context for the duration of [block], then restores the prior context.
 * Required because the real [com.finaxis.platform.lifecycle.PermissionGuard] implementation
 * touches a Spring `@RequestScope` bean that can only resolve while a request context is bound to
 * the thread, and this codebase has no HTTP/controller layer driving these services yet.
 */
inline fun <T> withRequestContext(block: () -> T): T {
    val previous = RequestContextHolder.getRequestAttributes()
    RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
    try {
        return block()
    } finally {
        if (previous != null) {
            RequestContextHolder.setRequestAttributes(previous)
        } else {
            RequestContextHolder.resetRequestAttributes()
        }
    }
}

/**
 * The market a fixture tenant is provisioned in (#513): its seeded pack, country, base currency and
 * time zone. Both constants name a pack the migrations seed, so a tenant bound to one is bound
 * through the real approval (ADR 0060 W2).
 */
data class TenantMarket(
    val packCode: String,
    val countryCode: String,
    val currencyCode: String,
    val timezone: String,
) {
    /** The two markets the regulatory tests provision tenants in. */
    companion object {
        /** The Kenyan market, the default of every fixture tenant. */
        val KENYA = TenantMarket(TestRegulatoryPacks.KENYA, "KE", "KES", "Africa/Nairobi")

        /** The Tanzanian market, bound to the seeded Tanzanian pack. */
        val TANZANIA =
            TenantMarket(TestRegulatoryPacks.TANZANIA, "TZ", "TZS", "Africa/Dar_es_Salaam")
    }
}
