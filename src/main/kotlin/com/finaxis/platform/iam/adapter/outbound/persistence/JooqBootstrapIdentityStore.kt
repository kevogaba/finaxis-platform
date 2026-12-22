package com.finaxis.platform.iam.adapter.outbound.persistence

import com.finaxis.platform.iam.application.port.outbound.ActiveBootstrapMembership
import com.finaxis.platform.iam.application.port.outbound.BootstrapIdentityStore
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import org.jooq.DSLContext
import org.springframework.stereotype.Repository
import java.util.UUID

/**
 * The jOOQ adapter behind [BootstrapIdentityStore] (#477). It matches by user id, never by a
 * username or an email, which an operator can edit. It reads every organisation, `PLATFORM`
 * included, and ignores the status of the organisation and of the user: the start-up check asks
 * only whether a membership is `ACTIVE`.
 *
 * A read in autocommit, one statement, no lock.
 */
@Repository
class JooqBootstrapIdentityStore(
    private val dsl: DSLContext,
) : BootstrapIdentityStore {
    override fun activeMemberships(userIds: Set<UUID>): List<ActiveBootstrapMembership> =
        dsl
            .select(
                USER_ORGANISATION_MEMBERSHIP.ID,
                USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID,
                USER_ORGANISATION_MEMBERSHIP.USER_ID,
            ).from(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS.eq(ACTIVE))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.`in`(userIds))
            .orderBy(
                USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID,
                USER_ORGANISATION_MEMBERSHIP.USER_ID,
            ).fetch { row ->
                ActiveBootstrapMembership(
                    membershipId = row.value1().required(),
                    organisationId = row.value2().required(),
                    userId = row.value3().required(),
                )
            }

    private companion object {
        const val ACTIVE = "ACTIVE"
    }
}

/** The non-null value of a column the schema declares `NOT NULL`; a null is a schema defect. */
private fun <T : Any> T?.required(): T = checkNotNull(this) { "a NOT NULL column read as null" }
