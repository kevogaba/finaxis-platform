package com.finaxis.platform.iam.adapter.outbound.persistence

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.iam.application.authority.AuthorityLimit
import com.finaxis.platform.iam.application.authority.AuthorityLimitFilter
import com.finaxis.platform.iam.application.authority.AuthorityLimitListing
import com.finaxis.platform.iam.application.authority.AuthorityLimitResolutionStore
import com.finaxis.platform.iam.application.authority.AuthorityLimitStore
import com.finaxis.platform.iam.application.authority.LimitInForce
import com.finaxis.platform.iam.application.authority.LimitsInForceQuery
import com.finaxis.platform.iam.application.authority.MAXIMUM_AUTHORITY_LIMIT_PAGE_SIZE
import com.finaxis.platform.iam.application.authority.NewAuthorityLimit
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.jooq.tables.records.AuthorityLimitRecord
import com.finaxis.platform.jooq.tables.references.AUTHORITY_LIMIT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.LocalDate
import java.util.UUID

/**
 * The `authority_limit` adapter behind [AuthorityLimitStore] (`V63`, #508, Task 4).
 *
 * As [JooqBusinessCalendarClosureStore]: every statement names the organisation, and a decision or
 * a supersession is guarded on the status it leaves from, so a caller that lost a race gets
 * `false` (or null) rather than a write over the other decision. Writes stamp the timestamps with
 * `DSL.currentOffsetDateTime()` and bump `row_version` from the stored value. The held-role query
 * is the one decision F of the plan describes: the membership, the assignment and the role must be
 * ACTIVE, and a BRANCH-scope assignment counts only for its branch while that branch is ACTIVE.
 */
@Component
class JooqAuthorityLimitStore(
    private val dsl: DSLContext,
) : AuthorityLimitStore,
    AuthorityLimitListing,
    AuthorityLimitResolutionStore {
    override fun insert(limit: NewAuthorityLimit): AuthorityLimit =
        dsl
            .insertInto(AUTHORITY_LIMIT)
            .set(AUTHORITY_LIMIT.ORGANISATION_ID, limit.organisationId)
            .set(AUTHORITY_LIMIT.SUBJECT_TYPE, limit.subjectType.name)
            .set(AUTHORITY_LIMIT.ROLE_ID, limit.roleId)
            .set(AUTHORITY_LIMIT.USER_ID, limit.userId)
            .set(AUTHORITY_LIMIT.OPERATION_CLASS, limit.operationClass.name)
            .set(AUTHORITY_LIMIT.CURRENCY_CODE, limit.currencyCode)
            .set(AUTHORITY_LIMIT.MAX_AMOUNT, limit.maxAmount)
            .set(AUTHORITY_LIMIT.EFFECTIVE_FROM, limit.effectiveFrom)
            .set(AUTHORITY_LIMIT.EFFECTIVE_TO, limit.effectiveTo)
            .set(AUTHORITY_LIMIT.STATUS, AuthorityLimitStatus.PENDING.name)
            .set(AUTHORITY_LIMIT.PROPOSED_BY, limit.proposedBy)
            .set(AUTHORITY_LIMIT.PROPOSED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.CREATED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.CREATED_BY, limit.proposedBy)
            .set(AUTHORITY_LIMIT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.UPDATED_BY, limit.proposedBy)
            .returning()
            .fetchSingle()
            .let(::toLimit)

    override fun findById(
        organisationId: UUID,
        id: UUID,
    ): AuthorityLimit? =
        dsl
            .selectFrom(AUTHORITY_LIMIT)
            .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisationId))
            .and(AUTHORITY_LIMIT.ID.eq(id))
            .fetchOne()
            ?.let(::toLimit)

    override fun lockById(
        organisationId: UUID,
        id: UUID,
    ): AuthorityLimit? {
        requireTransaction("Locking an authority limit")
        return dsl
            .selectFrom(AUTHORITY_LIMIT)
            .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisationId))
            .and(AUTHORITY_LIMIT.ID.eq(id))
            .forUpdate()
            .fetchOne()
            ?.let(::toLimit)
    }

    override fun lockLatestApproved(
        organisationId: UUID,
        subjectKey: UUID,
        operationClass: AuthorityOperationClass,
        currencyCode: String,
    ): AuthorityLimit? {
        requireTransaction("Locking an authority limit")
        return approvedOfKey(organisationId, subjectKey, operationClass, currencyCode)
            .forUpdate()
            .fetchOne()
            ?.let(::toLimit)
    }

    override fun latestApproved(
        organisationId: UUID,
        subjectKey: UUID,
        operationClass: AuthorityOperationClass,
        currencyCode: String,
    ): AuthorityLimit? =
        approvedOfKey(organisationId, subjectKey, operationClass, currencyCode)
            .fetchOne()
            ?.let(::toLimit)

    override fun decide(
        organisationId: UUID,
        id: UUID,
        to: AuthorityLimitStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean {
        require(to in DECISION_TARGETS) {
            "A pending authority limit moves to APPROVED, REJECTED or WITHDRAWN, not ${to.name}."
        }
        return dsl
            .update(AUTHORITY_LIMIT)
            .set(AUTHORITY_LIMIT.STATUS, to.name)
            .set(AUTHORITY_LIMIT.DECIDED_BY, actorId)
            .set(AUTHORITY_LIMIT.DECIDED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.DECISION_REASON, reason)
            .set(AUTHORITY_LIMIT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.UPDATED_BY, actorId)
            .set(AUTHORITY_LIMIT.ROW_VERSION, AUTHORITY_LIMIT.ROW_VERSION.plus(1))
            .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisationId))
            .and(AUTHORITY_LIMIT.ID.eq(id))
            .and(AUTHORITY_LIMIT.STATUS.eq(AuthorityLimitStatus.PENDING.name))
            .execute() == 1
    }

    override fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean =
        dsl
            .update(AUTHORITY_LIMIT)
            .set(AUTHORITY_LIMIT.STATUS, AuthorityLimitStatus.SUPERSEDED.name)
            .set(AUTHORITY_LIMIT.EFFECTIVE_TO, effectiveTo)
            .set(AUTHORITY_LIMIT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(AUTHORITY_LIMIT.UPDATED_BY, actorId)
            .set(AUTHORITY_LIMIT.ROW_VERSION, AUTHORITY_LIMIT.ROW_VERSION.plus(1))
            .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisationId))
            .and(AUTHORITY_LIMIT.ID.eq(id))
            .and(AUTHORITY_LIMIT.STATUS.eq(AuthorityLimitStatus.APPROVED.name))
            .execute() == 1

    override fun search(filter: AuthorityLimitFilter): List<AuthorityLimit> {
        require(filter.size in 1..MAXIMUM_AUTHORITY_LIMIT_PAGE_SIZE && filter.page >= 0) {
            "A page is non-negative and a page size is between 1 and " +
                "$MAXIMUM_AUTHORITY_LIMIT_PAGE_SIZE."
        }
        return dsl
            .selectFrom(AUTHORITY_LIMIT)
            .where(filterCondition(filter))
            .orderBy(AUTHORITY_LIMIT.PROPOSED_AT.desc(), AUTHORITY_LIMIT.ID.desc())
            .limit(filter.size)
            .offset(filter.page.toLong() * filter.size)
            .fetch()
            .map(::toLimit)
    }

    override fun count(filter: AuthorityLimitFilter): Long =
        dsl.fetchCount(AUTHORITY_LIMIT, filterCondition(filter)).toLong()

    override fun limitsInForce(query: LimitsInForceQuery): List<LimitInForce> {
        // subject_key is COALESCE(role_id, user_id): one IN over it uses all three leading
        // columns of idx_authority_limit_lookup. A role id and a user id never collide (uuidv7).
        val subjectKeys = query.roleIds.toSet() + query.userId
        return dsl
            .selectFrom(AUTHORITY_LIMIT)
            .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(query.organisationId))
            .and(AUTHORITY_LIMIT.OPERATION_CLASS.eq(query.operationClass.name))
            .and(AUTHORITY_LIMIT.CURRENCY_CODE.eq(query.currencyCode))
            .and(
                AUTHORITY_LIMIT.STATUS.`in`(
                    AuthorityLimitStatus.APPROVED.name,
                    AuthorityLimitStatus.SUPERSEDED.name,
                ),
            ).and(AUTHORITY_LIMIT.EFFECTIVE_FROM.le(query.onDate))
            .and(
                AUTHORITY_LIMIT.EFFECTIVE_TO.isNull.or(
                    AUTHORITY_LIMIT.EFFECTIVE_TO.ge(query.onDate),
                ),
            ).and(AUTHORITY_LIMIT.SUBJECT_KEY.`in`(subjectKeys))
            .fetch()
            .map {
                LimitInForce(
                    subjectType = AuthoritySubjectType.valueOf(checkNotNull(it.subjectType)),
                    subjectKey = checkNotNull(it.subjectKey),
                    maxAmount = checkNotNull(it.maxAmount),
                )
            }
    }

    override fun heldRoleIds(
        organisationId: UUID,
        userId: UUID,
        branchId: UUID?,
    ): Set<UUID> =
        dsl
            .selectDistinct(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .from(USER_ROLE_ASSIGNMENT)
            .join(USER_ORGANISATION_MEMBERSHIP)
            .on(
                USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(
                    USER_ROLE_ASSIGNMENT.ORGANISATION_ID,
                ),
            ).and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(USER_ROLE_ASSIGNMENT.USER_ID))
            .join(ROLE)
            .on(ROLE.ID.eq(USER_ROLE_ASSIGNMENT.ROLE_ID))
            .and(ROLE.ORGANISATION_ID.eq(USER_ROLE_ASSIGNMENT.ORGANISATION_ID))
            .leftJoin(BRANCH)
            .on(BRANCH.ORGANISATION_ID.eq(USER_ROLE_ASSIGNMENT.ORGANISATION_ID))
            .and(BRANCH.ID.eq(USER_ROLE_ASSIGNMENT.BRANCH_ID))
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(organisationId))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(userId))
            .and(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS.eq(ACTIVE))
            .and(USER_ROLE_ASSIGNMENT.STATUS.eq(ACTIVE))
            .and(ROLE.STATUS.eq(ACTIVE))
            .and(heldAtScope(branchId))
            .fetch(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .filterNotNull()
            .toSet()

    override fun functionalCurrencyOf(organisationId: UUID): String? =
        dsl
            .select(ORGANISATION.BASE_CURRENCY_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.BASE_CURRENCY_CODE)

    /** A tenant-scope assignment, or one on [branchId] while that branch is ACTIVE (decision F). */
    private fun heldAtScope(branchId: UUID?): Condition {
        val tenantScope = USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq(TENANT_SCOPE)
        if (branchId == null) return tenantScope
        return tenantScope.or(
            USER_ROLE_ASSIGNMENT.SCOPE_TYPE
                .eq(BRANCH_SCOPE)
                .and(USER_ROLE_ASSIGNMENT.BRANCH_ID.eq(branchId))
                .and(BRANCH.STATUS.eq(ACTIVE)),
        )
    }

    /** The APPROVED rows of one key, latest-starting first, at most one. */
    private fun approvedOfKey(
        organisationId: UUID,
        subjectKey: UUID,
        operationClass: AuthorityOperationClass,
        currencyCode: String,
    ) = dsl
        .selectFrom(AUTHORITY_LIMIT)
        .where(AUTHORITY_LIMIT.ORGANISATION_ID.eq(organisationId))
        .and(AUTHORITY_LIMIT.SUBJECT_KEY.eq(subjectKey))
        .and(AUTHORITY_LIMIT.OPERATION_CLASS.eq(operationClass.name))
        .and(AUTHORITY_LIMIT.CURRENCY_CODE.eq(currencyCode))
        .and(AUTHORITY_LIMIT.STATUS.eq(AuthorityLimitStatus.APPROVED.name))
        .orderBy(AUTHORITY_LIMIT.EFFECTIVE_FROM.desc())
        .limit(1)

    private fun filterCondition(filter: AuthorityLimitFilter): Condition =
        DSL.and(
            listOfNotNull(
                AUTHORITY_LIMIT.ORGANISATION_ID.eq(filter.organisationId),
                filter.subjectType?.let { AUTHORITY_LIMIT.SUBJECT_TYPE.eq(it.name) },
                filter.roleId?.let { AUTHORITY_LIMIT.ROLE_ID.eq(it) },
                filter.userId?.let { AUTHORITY_LIMIT.USER_ID.eq(it) },
                filter.operationClass?.let { AUTHORITY_LIMIT.OPERATION_CLASS.eq(it.name) },
                filter.status?.let { AUTHORITY_LIMIT.STATUS.eq(it.name) },
            ),
        )

    private fun requireTransaction(action: String) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "$action requires an active transaction."
        }
    }

    private fun toLimit(row: AuthorityLimitRecord) =
        AuthorityLimit(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            subjectType = AuthoritySubjectType.valueOf(checkNotNull(row.subjectType)),
            roleId = row.roleId,
            userId = row.userId,
            operationClass = AuthorityOperationClass.valueOf(checkNotNull(row.operationClass)),
            currencyCode = checkNotNull(row.currencyCode),
            maxAmount = checkNotNull(row.maxAmount),
            effectiveFrom = checkNotNull(row.effectiveFrom),
            effectiveTo = row.effectiveTo,
            status = AuthorityLimitStatus.valueOf(checkNotNull(row.status)),
            proposedBy = checkNotNull(row.proposedBy),
            proposedAt = checkNotNull(row.proposedAt).toInstant(),
            decidedBy = row.decidedBy,
            decidedAt = row.decidedAt?.toInstant(),
            decisionReason = row.decisionReason,
            rowVersion = checkNotNull(row.rowVersion),
        )

    private companion object {
        /** The statuses a pending limit may move to; anything else is a caller's bug. */
        val DECISION_TARGETS =
            setOf(
                AuthorityLimitStatus.APPROVED,
                AuthorityLimitStatus.REJECTED,
                AuthorityLimitStatus.WITHDRAWN,
            )

        /** The status and scope literals of the held-role rule (decision F). */
        const val ACTIVE = "ACTIVE"
        const val TENANT_SCOPE = "TENANT"
        const val BRANCH_SCOPE = "BRANCH"
    }
}
