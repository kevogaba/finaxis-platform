package com.finaxis.platform.iam.support

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One limit row a test writes: its subject (a role, or a user per [subjectType]), its class, amount
 * and window, who proposed it and, for an approved row, who approved it.
 *
 * The parameter order is not the order a reader would expect (the subject comes before the class
 * and the window, and the approver last), so every caller names each argument.
 */
data class LimitRow(
    val organisation: UUID,
    val subject: UUID,
    val operationClass: AuthorityOperationClass,
    val amount: String,
    val from: LocalDate,
    val proposedBy: UUID,
    val to: LocalDate? = null,
    val decidedBy: UUID? = null,
    val subjectType: AuthoritySubjectType = AuthoritySubjectType.ROLE,
    val currency: String = "KES",
)

/**
 * Test rows for `authority_limit` (#508, Task 4), written through the application role's
 * connection, the one production runs as. A subject is a real role or user of the tenant, because
 * the composite foreign key and `fk_authority_limit_user` refuse a row that names none.
 *
 * Labels are the reserved prefix `AL-STORE`. Every username and role code carries the full
 * UUIDv7, never a truncation of it.
 */
class AuthorityLimitRows(
    private val dsl: DSLContext,
) {
    /** A fresh ROLE of [organisation], active and not a system role. */
    fun newRole(organisation: UUID): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(ROLE)
            .set(ROLE.ORGANISATION_ID, organisation)
            .set(ROLE.ROLE_CODE, "AL-STORE-role-${uuidV7()}")
            .set(ROLE.ROLE_NAME, "AL-STORE role")
            .set(ROLE.SYSTEM_ROLE, false)
            .set(ROLE.STATUS, "ACTIVE")
            .set(ROLE.CREATED_AT, now)
            .set(ROLE.CREATED_BY, SystemActor.ID)
            .set(ROLE.UPDATED_AT, now)
            .set(ROLE.UPDATED_BY, SystemActor.ID)
            .returning(ROLE.ID)
            .fetchOne()
            ?.id ?: error("the role insert returned no id")
    }

    /** A fresh user account; it holds no membership until a test gives it one. */
    fun newUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "AL-STORE-user-$id")
            .set(USER_ACCOUNT.EMAIL, "AL-STORE-user-$id@authority-limit.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "AL-STORE user")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** Inserts an APPROVED limit described by [row], decided by `row.decidedBy`. Returns its id. */
    fun approved(row: LimitRow): UUID {
        val decidedBy = requireNotNull(row.decidedBy) { "an approved row names its approver" }
        return insert(row, status = "APPROVED", decidedBy = decidedBy)
    }

    /** Inserts a PENDING proposal described by [row]. Returns its id. */
    fun pending(row: LimitRow): UUID {
        require(row.decidedBy == null) { "a pending row has no approver" }
        return insert(row, status = "PENDING", decidedBy = null)
    }

    private fun insert(
        row: LimitRow,
        status: String,
        decidedBy: UUID?,
    ): UUID {
        val now = OffsetDateTime.now()
        val isRole = row.subjectType == AuthoritySubjectType.ROLE
        return dsl
            .insertInto(AUTHORITY_LIMIT)
            .set(AUTHORITY_LIMIT.ORGANISATION_ID, row.organisation)
            .set(AUTHORITY_LIMIT.SUBJECT_TYPE, row.subjectType.name)
            .set(AUTHORITY_LIMIT.ROLE_ID, if (isRole) row.subject else null)
            .set(AUTHORITY_LIMIT.USER_ID, if (isRole) null else row.subject)
            .set(AUTHORITY_LIMIT.OPERATION_CLASS, row.operationClass.name)
            .set(AUTHORITY_LIMIT.CURRENCY_CODE, row.currency)
            .set(AUTHORITY_LIMIT.MAX_AMOUNT, BigDecimal(row.amount))
            .set(AUTHORITY_LIMIT.EFFECTIVE_FROM, row.from)
            .set(AUTHORITY_LIMIT.EFFECTIVE_TO, row.to)
            .set(AUTHORITY_LIMIT.STATUS, status)
            .set(AUTHORITY_LIMIT.PROPOSED_BY, row.proposedBy)
            .set(AUTHORITY_LIMIT.PROPOSED_AT, now)
            .set(AUTHORITY_LIMIT.DECIDED_BY, decidedBy)
            .set(AUTHORITY_LIMIT.DECIDED_AT, if (decidedBy == null) null else now)
            .set(AUTHORITY_LIMIT.CREATED_AT, now)
            .set(AUTHORITY_LIMIT.CREATED_BY, row.proposedBy)
            .set(AUTHORITY_LIMIT.UPDATED_AT, now)
            .set(AUTHORITY_LIMIT.UPDATED_BY, row.proposedBy)
            .returning(AUTHORITY_LIMIT.ID)
            .fetchOne()
            ?.id ?: error("the authority limit insert returned no id")
    }

    /** The status column of the limit [id], read through the application role. */
    fun statusOf(id: UUID): String? =
        dsl
            .select(AUTHORITY_LIMIT.STATUS)
            .from(AUTHORITY_LIMIT)
            .where(AUTHORITY_LIMIT.ID.eq(id))
            .fetchOne(AUTHORITY_LIMIT.STATUS)
}
