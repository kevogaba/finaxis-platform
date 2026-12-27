package com.finaxis.platform.segregation

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.iam.application.authority.AuthorityLimitService
import com.finaxis.platform.iam.application.authority.ProposeAuthorityLimitCommand
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE_OVERRIDE
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.ROLE_PERMISSION
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.AssignUserToBranchCommand
import com.finaxis.platform.lifecycle.application.BranchAssignmentType
import com.finaxis.platform.lifecycle.application.BranchProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosureService
import com.finaxis.platform.lifecycle.application.calendar.ProposeClosureCommand
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequestStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.JSONB
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants one row of each lifecycle and IAM resource kind of a seeded tenant (#514, decision K):
 * the tenant's head office, the administrator's membership and role assignment, the tenant's
 * administrator role and one of its permission grants, the administrator's branch assignment, a
 * pending business-calendar closure and a pending authority limit (both proposed through their
 * services, as the administrator), and one audit event of the organisation.
 *
 * The administrator holds every `ACTIVE` `TENANT`-scope code, so each service call is made as the
 * administrator and is authorised by the real checks. Every call runs inside [withRequestContext],
 * as the services' own tests do.
 */
class LifecycleResourceSeeder(
    private val branches: BranchProvisioningService,
    private val closures: BusinessCalendarClosureService,
    private val switchRequests: MakerCheckerSwitchRequestStore,
    private val authorityLimits: AuthorityLimitService,
    private val dsl: DSLContext,
) {
    /** The kinds this seeder plants, with their ids, for a tenant [organisation] and [admin]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): Seeded {
        val businessDate = businessDateOf(organisation)
        val iam = seedIam(organisation, admin, marker)
        val caller = TenantCaller(admin, organisation)
        val closureReason = "$marker closure"
        val closure =
            withRequestContext {
                closures.propose(
                    ProposeClosureCommand(
                        caller = caller,
                        branchId = null,
                        closureDate = businessDate.plusDays(CLOSURE_OFFSET_DAYS),
                        reason = closureReason,
                    ),
                )
            }
        val limit =
            withRequestContext {
                authorityLimits.propose(
                    ProposeAuthorityLimitCommand(
                        caller = caller,
                        subjectType = AuthoritySubjectType.ROLE,
                        roleId = iam.getValue(ResourceKind.ROLE),
                        userId = null,
                        operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                        currencyCode = FUNCTIONAL_CURRENCY,
                        maxAmount = BigDecimal(LIMIT_AMOUNT),
                        effectiveFrom = businessDate.plusMonths(1),
                        effectiveTo = null,
                    ),
                )
            }
        val ids =
            iam +
                mapOf(
                    ResourceKind.ORGANISATION to organisation,
                    ResourceKind.USER to admin,
                    ResourceKind.CLOSURE to closure.id,
                    ResourceKind.SWITCH_REQUEST to switchRequestOf(organisation, admin, marker),
                    ResourceKind.BUSINESS_DATE_OVERRIDE to
                        overrideOf(organisation, admin, marker, businessDate),
                    ResourceKind.AUTHORITY_LIMIT to limit.id,
                    ResourceKind.AUDIT_EVENT to auditEventOf(organisation),
                )
        // The NotAnId samples (SegregationRegistry): a catalogue setting key (a read-only
        // mirror, so every tenant reads it), and a permission id of the global catalogue.
        val values =
            mapOf(
                "closure_reason" to closureReason,
                "setting_key" to TenantSettingCatalog.BASE_CURRENCY_KEY,
                "permission_id" to viewPermission().toString(),
                "data_key_version" to "1",
            )
        return Seeded(ids = ids, values = values)
    }

    private fun viewPermission(): UUID =
        checkNotNull(
            dsl
                .select(PERMISSION.ID)
                .from(PERMISSION)
                .where(PERMISSION.PERMISSION_CODE.eq(VIEW_PERMISSION))
                .fetchOne(PERMISSION.ID),
        )

    /**
     * A pending request to turn a switch off. No flow declares one yet, so it is written through
     * the store, which takes any well-formed key.
     */
    private fun switchRequestOf(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): UUID =
        switchRequests
            .insert(
                organisation,
                "require_maker_checker_for_segregation_probe",
                "$marker switch",
                admin,
            ).id

    /** A request to end [day] although a till is still open. */
    private fun overrideOf(
        organisation: UUID,
        admin: UUID,
        marker: String,
        day: LocalDate,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(BUSINESS_DATE_OVERRIDE)
            .set(BUSINESS_DATE_OVERRIDE.ORGANISATION_ID, organisation)
            .set(BUSINESS_DATE_OVERRIDE.BUSINESS_DATE, day)
            .set(BUSINESS_DATE_OVERRIDE.FAILED_CHECKS, JSONB.jsonb("""["tills_closed"]"""))
            .set(BUSINESS_DATE_OVERRIDE.REQUEST_REASON, "$marker override")
            .set(BUSINESS_DATE_OVERRIDE.STATUS, "PENDING")
            .set(BUSINESS_DATE_OVERRIDE.PROPOSED_BY, admin)
            .set(BUSINESS_DATE_OVERRIDE.PROPOSED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.CREATED_AT, now)
            .set(BUSINESS_DATE_OVERRIDE.UPDATED_AT, now)
            .returning(BUSINESS_DATE_OVERRIDE.ID)
            .fetchSingle()
            .id!!
    }

    /**
     * The organisation's head office, the administrator's membership, role assignment and branch
     * assignment, the `TENANT_ADMIN` role and one of its grants.
     */
    private fun seedIam(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): Map<ResourceKind, UUID> {
        val branch = headOfficeOf(organisation)
        val role = tenantAdminRoleOf(organisation)
        val branchAssignment =
            withRequestContext {
                branches.assignUser(
                    AssignUserToBranchCommand(
                        organisationId = organisation,
                        userId = admin,
                        branchId = branch,
                        assignmentType = BranchAssignmentType.HOME,
                        assignedBy = admin,
                    ),
                )
            }
        return mapOf(
            ResourceKind.BRANCH to branch,
            ResourceKind.MEMBERSHIP to membershipOf(organisation, admin),
            ResourceKind.ROLE to role,
            ResourceKind.ROLE_PERMISSION to firstRolePermissionOf(role, marker),
            ResourceKind.ROLE_ASSIGNMENT to roleAssignmentOf(organisation, admin, marker),
            ResourceKind.BRANCH_ASSIGNMENT to branchAssignment,
        )
    }

    private fun firstRolePermissionOf(
        role: UUID,
        marker: String,
    ): UUID =
        dsl
            .select(ROLE_PERMISSION.ID)
            .from(ROLE_PERMISSION)
            .where(ROLE_PERMISSION.ROLE_ID.eq(role))
            .orderBy(ROLE_PERMISSION.ID)
            .limit(1)
            .fetchOne(ROLE_PERMISSION.ID)
            ?: error("the TENANT_ADMIN role of $marker holds no permission")

    private fun roleAssignmentOf(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): UUID =
        dsl
            .select(USER_ROLE_ASSIGNMENT.ID)
            .from(USER_ROLE_ASSIGNMENT)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisation))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(admin))
            .orderBy(USER_ROLE_ASSIGNMENT.ID)
            .limit(1)
            .fetchOne(USER_ROLE_ASSIGNMENT.ID)
            ?: error("the administrator of $marker holds no role assignment")

    /** The lifecycle and IAM ids of one tenant, and the text the seeder wrote. */
    data class Seeded(
        val ids: Map<ResourceKind, UUID>,
        val values: Map<String, String>,
    )

    private fun businessDateOf(organisation: UUID): LocalDate =
        dsl
            .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            .from(BUSINESS_DATE)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
            ?: error("the tenant $organisation has no business date")

    private fun membershipOf(
        organisation: UUID,
        admin: UUID,
    ): UUID =
        dsl
            .select(USER_ORGANISATION_MEMBERSHIP.ID)
            .from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(organisation))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(admin))
            .fetchOne(USER_ORGANISATION_MEMBERSHIP.ID)
            ?: error("the administrator of $organisation has no membership")

    fun auditEventOf(organisation: UUID): UUID =
        dsl
            .select(AUDIT_EVENT.ID)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            // The newest row (uuidv7 ids sort by time): the audit list shows its newest page
            // first, and the approvals the accounting seeder makes later would push the oldest off.
            .orderBy(AUDIT_EVENT.ID.desc())
            .limit(1)
            .fetchOne(AUDIT_EVENT.ID)
            ?: error("the organisation $organisation has no audit event")

    /** The head office: the one branch the provisioning of [organisation] created. */
    private fun headOfficeOf(organisation: UUID): UUID =
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisation))
            .orderBy(BRANCH.ID)
            .limit(1)
            .fetchOne(BRANCH.ID)
            ?: error("the organisation $organisation has no head office")

    /** The seeded `TENANT_ADMIN` role of [organisation]. */
    private fun tenantAdminRoleOf(organisation: UUID): UUID =
        dsl
            .select(ROLE.ID)
            .from(ROLE)
            .where(ROLE.ORGANISATION_ID.eq(organisation))
            .and(ROLE.ROLE_CODE.eq("TENANT_ADMIN"))
            .fetchOne(ROLE.ID)
            ?: error("the organisation $organisation has no TENANT_ADMIN role")

    private companion object {
        /** The functional currency of the Kenyan market every segregation tenant is in. */
        const val FUNCTIONAL_CURRENCY = "KES"

        /** A catalogue permission every tenant's catalogue holds: the `{permission_id}` sample. */
        const val VIEW_PERMISSION = "branch.view"

        /** A closure is proposed this many days after the business date. */
        const val CLOSURE_OFFSET_DAYS = 14L

        /** The amount of the seeded authority limit. */
        const val LIMIT_AMOUNT = "250000"
    }
}
