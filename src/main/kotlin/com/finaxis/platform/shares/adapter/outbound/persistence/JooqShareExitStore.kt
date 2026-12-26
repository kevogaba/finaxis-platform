package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.jooq.tables.references.SHARE_OPENING_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareExitStore
import com.finaxis.platform.shares.application.account.UnfinishedShares
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareMovementType
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** The accounts of a member who is leaving (`V102`-`V105`); tenant-scoped throughout. */
@Component
class JooqShareExitStore(
    private val dsl: DSLContext,
) : ShareExitStore {
    override fun unfinished(
        organisationId: UUID,
        memberId: UUID,
        batchId: UUID?,
    ): UnfinishedShares {
        val accounts =
            dsl
                .selectAccounts(organisationId, SHARE_ACCOUNT.MEMBER_ID.eq(memberId))
                .fetch { it.toShareAccount() }
        val ids = accounts.map { it.id }
        return UnfinishedShares(
            held = accounts.any { it.paidAmount.signum() != 0 },
            requested = ids.isNotEmpty() && requested(organisationId, ids),
            opening =
                batchId != null &&
                    dsl.fetchExists(
                        SHARE_OPENING_LINE,
                        SHARE_OPENING_LINE.ORGANISATION_ID
                            .eq(organisationId)
                            .and(SHARE_OPENING_LINE.OPENING_BALANCE_BATCH_ID.eq(batchId))
                            .and(SHARE_OPENING_LINE.SHARE_ACCOUNT_ID.`in`(ids)),
                    ),
        )
    }

    private fun requested(
        organisationId: UUID,
        accountIds: List<UUID>,
    ): Boolean {
        val pending = ShareRequestStatus.PENDING.name
        return dsl.fetchExists(
            SHARE_TRANSFER,
            SHARE_TRANSFER.ORGANISATION_ID
                .eq(organisationId)
                .and(SHARE_TRANSFER.STATUS.eq(pending))
                .and(SHARE_TRANSFER.FROM_ACCOUNT_ID.`in`(accountIds)),
        ) ||
            dsl.fetchExists(
                SHARE_OFFSET,
                SHARE_OFFSET.ORGANISATION_ID
                    .eq(organisationId)
                    .and(SHARE_OFFSET.STATUS.eq(pending))
                    .and(SHARE_OFFSET.SHARE_ACCOUNT_ID.`in`(accountIds)),
            ) ||
            dsl.fetchExists(
                dsl
                    .selectOne()
                    .from(SHARE_REVERSAL)
                    .join(SHARE_MOVEMENT)
                    .on(SHARE_MOVEMENT.ORGANISATION_ID.eq(SHARE_REVERSAL.ORGANISATION_ID))
                    .and(SHARE_MOVEMENT.ID.eq(SHARE_REVERSAL.SHARE_MOVEMENT_ID))
                    .where(SHARE_REVERSAL.ORGANISATION_ID.eq(organisationId))
                    .and(SHARE_REVERSAL.STATUS.eq(pending))
                    .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.`in`(accountIds)),
            )
    }

    override fun closeEmpty(
        organisationId: UUID,
        memberId: UUID,
        closedOn: LocalDate,
        actorId: UUID,
    ): List<ShareAccount> {
        val empty: Condition =
            SHARE_ACCOUNT.MEMBER_ID
                .eq(memberId)
                .and(SHARE_ACCOUNT.STATUS.eq(ShareAccountStatus.OPEN.name))
                .and(SHARE_BALANCE.PAID_AMOUNT.eq(BigDecimal.ZERO))
        val accounts =
            dsl
                .selectAccounts(organisationId, empty)
                .orderBy(SHARE_ACCOUNT.ID)
                .forUpdate()
                .of(SHARE_ACCOUNT, SHARE_BALANCE)
                .fetch { it.toShareAccount() }
        dsl
            .update(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.STATUS, ShareAccountStatus.CLOSED.name)
            .set(SHARE_ACCOUNT.CLOSED_ON, closedOn)
            .set(SHARE_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_ACCOUNT.UPDATED_BY, actorId)
            .set(SHARE_ACCOUNT.ROW_VERSION, SHARE_ACCOUNT.ROW_VERSION.plus(1))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SHARE_ACCOUNT.ID.`in`(accounts.map { it.id }))
            .execute()
        return accounts.sortedBy { it.accountNumber }
    }

    override fun transferredOutSince(
        account: ShareAccount,
        since: Instant,
    ): BigDecimal {
        val reversal = SHARE_MOVEMENT.`as`("reversal")
        val taken = DSL.coalesce(DSL.sum(SHARE_MOVEMENT.AMOUNT), BigDecimal.ZERO).neg()
        return checkNotNull(
            dsl
                .select(taken)
                .from(SHARE_MOVEMENT)
                .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(account.organisationId))
                .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account.id))
                .and(SHARE_MOVEMENT.MOVEMENT_TYPE.eq(ShareMovementType.TRANSFER_OUT.name))
                .and(SHARE_MOVEMENT.CREATED_AT.ge(since.atOffset(ZoneOffset.UTC)))
                .andNotExists(
                    dsl
                        .selectOne()
                        .from(reversal)
                        .where(reversal.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                        .and(reversal.REVERSES_MOVEMENT_ID.eq(SHARE_MOVEMENT.ID)),
                ).fetchSingle()
                .value1(),
        )
    }
}
