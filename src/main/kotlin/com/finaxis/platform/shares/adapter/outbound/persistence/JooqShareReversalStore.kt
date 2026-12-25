package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.shares.application.account.ShareReversal
import com.finaxis.platform.shares.application.account.ShareReversalStore
import com.finaxis.platform.shares.domain.ShareReversalStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `share_reversal` (`V102`), read with its movement's account; tenant-scoped throughout. */
@Component
class JooqShareReversalStore(
    private val dsl: DSLContext,
) : ShareReversalStore {
    override fun insert(
        organisationId: UUID,
        movementId: UUID,
        proposedBy: UUID,
        reason: String,
    ): ShareReversal {
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(SHARE_REVERSAL)
                    .set(SHARE_REVERSAL.ORGANISATION_ID, organisationId)
                    .set(SHARE_REVERSAL.SHARE_MOVEMENT_ID, movementId)
                    .set(SHARE_REVERSAL.STATUS, ShareReversalStatus.PENDING.name)
                    .set(SHARE_REVERSAL.REQUEST_REASON, reason)
                    .set(SHARE_REVERSAL.PROPOSED_BY, proposedBy)
                    .set(SHARE_REVERSAL.PROPOSED_AT, now)
                    .set(SHARE_REVERSAL.CREATED_AT, now)
                    .set(SHARE_REVERSAL.CREATED_BY, proposedBy)
                    .set(SHARE_REVERSAL.UPDATED_AT, now)
                    .set(SHARE_REVERSAL.UPDATED_BY, proposedBy)
                    .returning(SHARE_REVERSAL.ID)
                    .fetchSingle()
                    .id,
            )
        return checkNotNull(find(organisationId, id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareReversal? =
        dsl
            .selectReversals(organisationId, SHARE_REVERSAL.ID.eq(id))
            .fetchOne { it.toShareReversal() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareReversal? =
        dsl
            .selectReversals(organisationId, SHARE_REVERSAL.ID.eq(id))
            .forUpdate()
            .of(SHARE_REVERSAL)
            .fetchOne { it.toShareReversal() }

    override fun hasPending(
        organisationId: UUID,
        movementId: UUID,
    ): Boolean =
        dsl.fetchExists(
            SHARE_REVERSAL,
            SHARE_REVERSAL.ORGANISATION_ID.eq(organisationId),
            SHARE_REVERSAL.SHARE_MOVEMENT_ID.eq(movementId),
            SHARE_REVERSAL.STATUS.eq(ShareReversalStatus.PENDING.name),
        )

    override fun decide(
        reversal: ShareReversal,
        to: ShareReversalStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean {
        val self = to == ShareReversalStatus.APPROVED && reversal.proposedBy == actorId
        val now = DSL.currentOffsetDateTime()
        return dsl
            .update(SHARE_REVERSAL)
            .set(SHARE_REVERSAL.STATUS, to.name)
            .set(SHARE_REVERSAL.DECIDED_BY, actorId)
            .set(SHARE_REVERSAL.DECIDED_AT, now)
            .set(SHARE_REVERSAL.DECISION_REASON, reason)
            .set(SHARE_REVERSAL.SELF_APPROVED, self)
            .set(SHARE_REVERSAL.UPDATED_AT, now)
            .set(SHARE_REVERSAL.UPDATED_BY, actorId)
            .set(SHARE_REVERSAL.ROW_VERSION, SHARE_REVERSAL.ROW_VERSION.plus(1))
            .where(SHARE_REVERSAL.ORGANISATION_ID.eq(reversal.organisationId))
            .and(SHARE_REVERSAL.ID.eq(reversal.id))
            .and(SHARE_REVERSAL.STATUS.eq(ShareReversalStatus.PENDING.name))
            .execute() == 1
    }
}

/** Reversals with the account of their movement, scoped to one tenant. */
internal fun DSLContext.selectReversals(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        SHARE_REVERSAL.asterisk(),
        SHARE_ACCOUNT.ID.`as`(ACCOUNT_ID),
        SHARE_ACCOUNT.ACCOUNT_NUMBER,
        SHARE_ACCOUNT.MEMBER_ID,
        SHARE_ACCOUNT.BRANCH_ID,
    ).from(SHARE_REVERSAL)
        .join(SHARE_MOVEMENT)
        .on(SHARE_MOVEMENT.ORGANISATION_ID.eq(SHARE_REVERSAL.ORGANISATION_ID))
        .and(SHARE_MOVEMENT.ID.eq(SHARE_REVERSAL.SHARE_MOVEMENT_ID))
        .join(SHARE_ACCOUNT)
        .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
        .and(SHARE_ACCOUNT.ID.eq(SHARE_MOVEMENT.SHARE_ACCOUNT_ID))
        .where(SHARE_REVERSAL.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The reversal a row of [selectReversals] holds. */
internal fun Record.toShareReversal() =
    ShareReversal(
        id = checkNotNull(get(SHARE_REVERSAL.ID)),
        organisationId = checkNotNull(get(SHARE_REVERSAL.ORGANISATION_ID)),
        shareMovementId = checkNotNull(get(SHARE_REVERSAL.SHARE_MOVEMENT_ID)),
        shareAccountId = checkNotNull(get(ACCOUNT_ID, UUID::class.java)),
        accountNumber = checkNotNull(get(SHARE_ACCOUNT.ACCOUNT_NUMBER)),
        memberId = checkNotNull(get(SHARE_ACCOUNT.MEMBER_ID)),
        branchId = checkNotNull(get(SHARE_ACCOUNT.BRANCH_ID)),
        status = ShareReversalStatus.valueOf(checkNotNull(get(SHARE_REVERSAL.STATUS))),
        requestReason = checkNotNull(get(SHARE_REVERSAL.REQUEST_REASON)),
        proposedBy = checkNotNull(get(SHARE_REVERSAL.PROPOSED_BY)),
        proposedAt = checkNotNull(get(SHARE_REVERSAL.PROPOSED_AT)).toInstant(),
        decidedBy = get(SHARE_REVERSAL.DECIDED_BY),
        decidedAt = get(SHARE_REVERSAL.DECIDED_AT)?.toInstant(),
        decisionReason = get(SHARE_REVERSAL.DECISION_REASON),
        selfApproved = checkNotNull(get(SHARE_REVERSAL.SELF_APPROVED)),
        rowVersion = checkNotNull(get(SHARE_REVERSAL.ROW_VERSION)),
    )

private const val ACCOUNT_ID = "share_account_id"
