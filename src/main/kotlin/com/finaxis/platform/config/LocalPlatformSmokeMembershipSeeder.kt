package com.finaxis.platform.config

import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import org.jooq.DSLContext
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

private const val LOCAL_PROFILE_EXPRESSION = "local & !production"

/**
 * Seeds the platform privileges the local smoke path and runbooks need, only when the explicit
 * local profile is active: `local.admin` and `local.checker` are both platform super
 * administrators, so that a platform act and its second person can both be performed locally.
 */
@Component
@Profile(LOCAL_PROFILE_EXPRESSION)
class LocalPlatformSmokeMembershipSeeder(
    private val dsl: DSLContext,
    private val clock: Clock,
) : ApplicationRunner {
    /** Creates each fixed local platform membership and role assignment that is absent. */
    @Transactional
    override fun run(args: ApplicationArguments) {
        val now = OffsetDateTime.now(clock)
        LOCAL_OPERATORS.forEach {
            seedMembership(it, now)
            seedPlatformSuperAdministratorRole(it, now)
        }
    }

    private fun seedMembership(
        operator: LocalOperator,
        now: OffsetDateTime,
    ) {
        if (membershipExists(operator)) {
            return
        }

        dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ID, operator.membershipId)
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, PLATFORM_ORGANISATION_ID)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, operator.userId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, ACTIVE)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, ADMIN)
            .set(USER_ORGANISATION_MEMBERSHIP.JOINED_AT, now)
            // An ACTIVE membership holds a member number (#287), taken as an activation takes it.
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                ReferenceSequences.next(
                    dsl,
                    PLATFORM_ORGANISATION_ID,
                    ReferenceSequences.MEMBER,
                    now,
                ),
            ).set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            .onConflictDoNothing()
            .execute()
    }

    private fun seedPlatformSuperAdministratorRole(
        operator: LocalOperator,
        now: OffsetDateTime,
    ) {
        if (platformSuperAdministratorRoleExists(operator)) {
            return
        }

        dsl
            .insertInto(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.ID, operator.roleAssignmentId)
            .set(USER_ROLE_ASSIGNMENT.ORGANISATION_ID, PLATFORM_ORGANISATION_ID)
            .set(USER_ROLE_ASSIGNMENT.USER_ID, operator.userId)
            .set(USER_ROLE_ASSIGNMENT.ROLE_ID, PLATFORM_SUPER_ADMIN_ROLE_ID)
            .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, TENANT)
            .set(USER_ROLE_ASSIGNMENT.STATUS, ACTIVE)
            .set(USER_ROLE_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.CREATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .onConflictDoNothing()
            .execute()
    }

    private fun membershipExists(operator: LocalOperator): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(USER_ORGANISATION_MEMBERSHIP)
                .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(PLATFORM_ORGANISATION_ID))
                .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(operator.userId)),
        )

    private fun platformSuperAdministratorRoleExists(operator: LocalOperator): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(USER_ROLE_ASSIGNMENT)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(PLATFORM_ORGANISATION_ID))
                .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(operator.userId))
                .and(USER_ROLE_ASSIGNMENT.ROLE_ID.eq(PLATFORM_SUPER_ADMIN_ROLE_ID))
                .and(USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq(TENANT))
                .and(USER_ROLE_ASSIGNMENT.STATUS.eq(ACTIVE)),
        )

    /** A seeded local identity and the fixed ids of what this seeder gives it. */
    private data class LocalOperator(
        val userId: UUID,
        val membershipId: UUID,
        val roleAssignmentId: UUID,
    )

    private companion object {
        const val ACTIVE = "ACTIVE"
        const val ADMIN = "ADMIN"
        const val TENANT = "TENANT"

        val PLATFORM_ORGANISATION_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
        val PLATFORM_SUPER_ADMIN_ROLE_ID: UUID =
            UUID.fromString("50000000-0000-0000-0000-000000000001")

        /** `local.admin` (V3) and `local.checker` (V4). */
        val LOCAL_OPERATORS =
            listOf(
                LocalOperator(
                    userId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
                    membershipId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd"),
                    roleAssignmentId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"),
                ),
                LocalOperator(
                    userId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd01"),
                    membershipId = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddddde"),
                    roleAssignmentId = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeef"),
                ),
            )
    }
}
