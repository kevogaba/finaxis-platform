package com.finaxis.platform.iam.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.ReferenceSequences
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.application.port.outbound.FirstPlatformAdministratorStore
import com.finaxis.platform.iam.application.port.outbound.NewPlatformIdentity
import com.finaxis.platform.iam.application.port.outbound.PlatformRoleHolder
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.UserStatus
import com.finaxis.platform.jooq.tables.references.KEYCLOAK_IDENTITY_LINK
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.time.Clock
import java.time.ZoneOffset
import java.util.UUID

/** The jOOQ adapter behind [FirstPlatformAdministratorStore] (#719). */
@Repository
class JooqFirstPlatformAdministratorStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : FirstPlatformAdministratorStore {
    override fun lockHolders(
        organisationId: UUID,
        roleId: UUID,
    ): List<PlatformRoleHolder> =
        dsl
            .select(
                USER_ACCOUNT.ID,
                USER_ACCOUNT.STATUS,
                USER_ORGANISATION_MEMBERSHIP.ID,
                USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS,
                USER_ROLE_ASSIGNMENT.ASSIGNED_BY,
                KEYCLOAK_IDENTITY_LINK.SUBJECT,
            ).from(USER_ROLE_ASSIGNMENT)
            .join(USER_ACCOUNT)
            .on(USER_ACCOUNT.ID.eq(USER_ROLE_ASSIGNMENT.USER_ID))
            .join(USER_ORGANISATION_MEMBERSHIP)
            .on(
                USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(
                    USER_ROLE_ASSIGNMENT.ORGANISATION_ID,
                ),
            ).and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(USER_ROLE_ASSIGNMENT.USER_ID))
            .leftJoin(KEYCLOAK_IDENTITY_LINK)
            .on(KEYCLOAK_IDENTITY_LINK.USER_ID.eq(USER_ACCOUNT.ID))
            .and(KEYCLOAK_IDENTITY_LINK.PROVIDER.eq(KEYCLOAK))
            .and(KEYCLOAK_IDENTITY_LINK.UNLINKED_AT.isNull)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
            .and(USER_ROLE_ASSIGNMENT.ROLE_ID.eq(roleId))
            .and(USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq(TENANT))
            .and(USER_ROLE_ASSIGNMENT.STATUS.eq(ACTIVE))
            .orderBy(USER_ACCOUNT.ID)
            .forUpdate()
            .of(USER_ACCOUNT)
            .fetch()
            .groupBy { it[USER_ACCOUNT.ID].required() }
            .map { (userId, rows) ->
                val row = rows.first()
                PlatformRoleHolder(
                    userId = userId,
                    userStatus = UserStatus.valueOf(row[USER_ACCOUNT.STATUS].required()),
                    membershipId = row[USER_ORGANISATION_MEMBERSHIP.ID].required(),
                    membershipStatus =
                        MembershipStatus.valueOf(
                            row[USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS].required(),
                        ),
                    assignedBy = row[USER_ROLE_ASSIGNMENT.ASSIGNED_BY],
                    liveSubjects = rows.mapNotNull { it[KEYCLOAK_IDENTITY_LINK.SUBJECT] }.toSet(),
                )
            }

    override fun linkedSubjects(subjects: Collection<String>): Map<String, UUID> =
        dsl
            .select(KEYCLOAK_IDENTITY_LINK.SUBJECT, KEYCLOAK_IDENTITY_LINK.USER_ID)
            .from(KEYCLOAK_IDENTITY_LINK)
            .where(KEYCLOAK_IDENTITY_LINK.PROVIDER.eq(KEYCLOAK))
            .and(KEYCLOAK_IDENTITY_LINK.SUBJECT.`in`(subjects))
            .fetch()
            .associate { it.value1().required() to it.value2().required() }

    override fun createIdentity(identity: NewPlatformIdentity): UUID {
        val now = clock.instant().atOffset(ZoneOffset.UTC)
        val handle = "platform-admin-${identity.userId}"
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, identity.userId)
            .set(USER_ACCOUNT.USERNAME, handle)
            .set(USER_ACCOUNT.EMAIL, "$handle@$PLACEHOLDER_DOMAIN")
            .set(USER_ACCOUNT.DISPLAY_NAME, PLACEHOLDER_NAME)
            .set(USER_ACCOUNT.STATUS, UserStatus.INVITED.name)
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        dsl
            .insertInto(KEYCLOAK_IDENTITY_LINK)
            .set(KEYCLOAK_IDENTITY_LINK.USER_ID, identity.userId)
            .set(KEYCLOAK_IDENTITY_LINK.PROVIDER, KEYCLOAK)
            .set(KEYCLOAK_IDENTITY_LINK.SUBJECT, identity.subject)
            .set(KEYCLOAK_IDENTITY_LINK.REALM_NAME, identity.realmName)
            .set(KEYCLOAK_IDENTITY_LINK.LINKED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.CREATED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.CREATED_BY, SystemActor.ID)
            .set(KEYCLOAK_IDENTITY_LINK.UPDATED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.UPDATED_BY, SystemActor.ID)
            .execute()
        return dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, identity.organisationId)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, identity.userId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, ACTIVE)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, ADMIN)
            .set(USER_ORGANISATION_MEMBERSHIP.JOINED_AT, now)
            // An ACTIVE membership holds a member number (V38), taken as an activation takes it.
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                ReferenceSequences.next(
                    dsl,
                    identity.organisationId,
                    ReferenceSequences.MEMBER,
                    now,
                ),
            ).set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.CREATED_BY, SystemActor.ID)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_BY, SystemActor.ID)
            .returning(USER_ORGANISATION_MEMBERSHIP.ID)
            .fetchOne()
            ?.id
            .required()
    }

    private companion object {
        const val KEYCLOAK = "KEYCLOAK"
        const val TENANT = "TENANT"
        const val ACTIVE = "ACTIVE"
        const val ADMIN = "ADMIN"
        const val PLACEHOLDER_NAME = "Platform Administrator"

        /** `.invalid` is reserved (RFC 2606), so no mail can ever be delivered to it. */
        const val PLACEHOLDER_DOMAIN = "first-administrator.invalid"
    }
}

/** The non-null value of a column the schema declares `NOT NULL`; a null is a schema defect. */
private fun <T : Any> T?.required(): T = checkNotNull(this) { "a NOT NULL column read as null" }
