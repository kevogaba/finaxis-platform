package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
import com.finaxis.platform.shares.application.account.CommitteeMinute
import com.finaxis.platform.shares.application.account.NewShareTransfer
import com.finaxis.platform.shares.application.account.ShareTransfer
import com.finaxis.platform.shares.application.account.ShareTransferApproval
import com.finaxis.platform.shares.application.account.ShareTransferStore
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `share_transfer` (`V103`), read with the account the shares leave; tenant-scoped throughout. */
@Component
class JooqShareTransferStore(
    private val dsl: DSLContext,
) : ShareTransferStore {
    override fun insert(transfer: NewShareTransfer): ShareTransfer {
        val organisationId = transfer.from.organisationId
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(SHARE_TRANSFER)
                    .set(SHARE_TRANSFER.ORGANISATION_ID, organisationId)
                    .set(SHARE_TRANSFER.FROM_ACCOUNT_ID, transfer.from.id)
                    .set(SHARE_TRANSFER.TO_MEMBER_ID, transfer.toMemberId)
                    .set(SHARE_TRANSFER.AMOUNT, transfer.amount)
                    .set(SHARE_TRANSFER.STATUS, ShareRequestStatus.PENDING.name)
                    .set(SHARE_TRANSFER.REQUEST_REASON, transfer.reason)
                    .set(SHARE_TRANSFER.PROPOSED_BY, transfer.requestedBy)
                    .set(SHARE_TRANSFER.PROPOSED_AT, now)
                    .set(SHARE_TRANSFER.CREATED_AT, now)
                    .set(SHARE_TRANSFER.CREATED_BY, transfer.requestedBy)
                    .set(SHARE_TRANSFER.UPDATED_AT, now)
                    .set(SHARE_TRANSFER.UPDATED_BY, transfer.requestedBy)
                    .returning(SHARE_TRANSFER.ID)
                    .fetchSingle()
                    .id,
            )
        return checkNotNull(find(organisationId, id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareTransfer? =
        dsl
            .selectTransfers(organisationId, SHARE_TRANSFER.ID.eq(id))
            .fetchOne { it.toShareTransfer() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareTransfer? =
        dsl
            .selectTransfers(organisationId, SHARE_TRANSFER.ID.eq(id))
            .forUpdate()
            .of(SHARE_TRANSFER)
            .fetchOne { it.toShareTransfer() }

    override fun approve(
        transfer: ShareTransfer,
        approval: ShareTransferApproval,
        actorId: UUID,
    ): Boolean =
        decide(
            transfer,
            ShareRequestStatus.APPROVED,
            actorId,
            mapOf(
                SHARE_TRANSFER.TO_ACCOUNT_ID to approval.toAccountId,
                SHARE_TRANSFER.COMMITTEE_MINUTE_REFERENCE to approval.minute.reference,
                SHARE_TRANSFER.COMMITTEE_MET_ON to approval.minute.metOn,
                SHARE_TRANSFER.SELF_APPROVED to (transfer.requestedBy == actorId),
            ),
        )

    override fun close(
        transfer: ShareTransfer,
        to: ShareRequestStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean = decide(transfer, to, actorId, mapOf(SHARE_TRANSFER.DECISION_REASON to reason))

    override fun page(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareTransfer> {
        val matches =
            visibleShareAccounts(visibleBranchIds)
                .and(status?.let { SHARE_TRANSFER.STATUS.eq(it.name) } ?: DSL.noCondition())
        val select = dsl.selectTransfers(organisationId, matches)
        return SharePage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(SHARE_TRANSFER.PROPOSED_AT.desc(), SHARE_TRANSFER.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toShareTransfer() },
        )
    }

    private fun decide(
        transfer: ShareTransfer,
        to: ShareRequestStatus,
        actorId: UUID,
        outcome: Map<out Field<*>, Any?>,
    ): Boolean {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .update(SHARE_TRANSFER)
            .set(SHARE_TRANSFER.STATUS, to.name)
            .set(SHARE_TRANSFER.DECIDED_BY, actorId)
            .set(SHARE_TRANSFER.DECIDED_AT, now)
            .set(SHARE_TRANSFER.UPDATED_AT, now)
            .set(SHARE_TRANSFER.UPDATED_BY, actorId)
            .set(SHARE_TRANSFER.ROW_VERSION, SHARE_TRANSFER.ROW_VERSION.plus(1))
            .set(outcome)
            .where(SHARE_TRANSFER.ORGANISATION_ID.eq(transfer.organisationId))
            .and(SHARE_TRANSFER.ID.eq(transfer.id))
            .and(SHARE_TRANSFER.STATUS.eq(ShareRequestStatus.PENDING.name))
            .execute() == 1
    }
}

/** Transfers with the account they leave, scoped to one tenant. */
internal fun DSLContext.selectTransfers(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        SHARE_TRANSFER.asterisk(),
        SHARE_ACCOUNT.ACCOUNT_NUMBER,
        SHARE_ACCOUNT.MEMBER_ID,
        SHARE_ACCOUNT.BRANCH_ID,
        SHARE_PRODUCT.CURRENCY_CODE,
    ).from(SHARE_TRANSFER)
        .join(SHARE_ACCOUNT)
        .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_TRANSFER.ORGANISATION_ID))
        .and(SHARE_ACCOUNT.ID.eq(SHARE_TRANSFER.FROM_ACCOUNT_ID))
        .join(SHARE_PRODUCT)
        .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
        .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
        .where(SHARE_TRANSFER.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The transfer a row of [selectTransfers] holds. */
internal fun Record.toShareTransfer() =
    ShareTransfer(
        id = checkNotNull(get(SHARE_TRANSFER.ID)),
        organisationId = checkNotNull(get(SHARE_TRANSFER.ORGANISATION_ID)),
        fromAccountId = checkNotNull(get(SHARE_TRANSFER.FROM_ACCOUNT_ID)),
        fromAccountNumber = checkNotNull(get(SHARE_ACCOUNT.ACCOUNT_NUMBER)),
        fromMemberId = checkNotNull(get(SHARE_ACCOUNT.MEMBER_ID)),
        branchId = checkNotNull(get(SHARE_ACCOUNT.BRANCH_ID)),
        toMemberId = checkNotNull(get(SHARE_TRANSFER.TO_MEMBER_ID)),
        toAccountId = get(SHARE_TRANSFER.TO_ACCOUNT_ID),
        amount = checkNotNull(get(SHARE_TRANSFER.AMOUNT)),
        currencyCode = checkNotNull(get(SHARE_PRODUCT.CURRENCY_CODE)),
        status = ShareRequestStatus.valueOf(checkNotNull(get(SHARE_TRANSFER.STATUS))),
        requestReason = checkNotNull(get(SHARE_TRANSFER.REQUEST_REASON)),
        minute =
            get(SHARE_TRANSFER.COMMITTEE_MINUTE_REFERENCE)?.let {
                CommitteeMinute(it, checkNotNull(get(SHARE_TRANSFER.COMMITTEE_MET_ON)))
            },
        requestedBy = checkNotNull(get(SHARE_TRANSFER.PROPOSED_BY)),
        requestedAt = checkNotNull(get(SHARE_TRANSFER.PROPOSED_AT)).toInstant(),
        decidedBy = get(SHARE_TRANSFER.DECIDED_BY),
        decidedAt = get(SHARE_TRANSFER.DECIDED_AT)?.toInstant(),
        decisionReason = get(SHARE_TRANSFER.DECISION_REASON),
        selfApproved = checkNotNull(get(SHARE_TRANSFER.SELF_APPROVED)),
        rowVersion = checkNotNull(get(SHARE_TRANSFER.ROW_VERSION)),
    )
