package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.account.NewShareOffset
import com.finaxis.platform.shares.application.account.ShareOffset
import com.finaxis.platform.shares.application.account.ShareOffsetGrounds
import com.finaxis.platform.shares.application.account.ShareOffsetStore
import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.ShareRequestStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `share_offset` (`V105`), read with the account it takes from; tenant-scoped throughout. */
@Component
class JooqShareOffsetStore(
    private val dsl: DSLContext,
) : ShareOffsetStore {
    override fun insert(offset: NewShareOffset): ShareOffset {
        val organisationId = offset.account.organisationId
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(SHARE_OFFSET)
                    .set(SHARE_OFFSET.ORGANISATION_ID, organisationId)
                    .set(SHARE_OFFSET.SHARE_ACCOUNT_ID, offset.account.id)
                    .set(SHARE_OFFSET.OFFSET_KIND, offset.grounds.kind.name)
                    .set(SHARE_OFFSET.LOAN_REFERENCE, offset.grounds.loanReference)
                    .set(SHARE_OFFSET.AMOUNT, offset.amount)
                    .set(SHARE_OFFSET.NOTICE_GIVEN_ON, offset.grounds.noticeGivenOn)
                    .set(SHARE_OFFSET.APPROVING_OFFICERS, offset.grounds.approvingOfficers.toJson())
                    .set(SHARE_OFFSET.STATUS, ShareRequestStatus.PENDING.name)
                    .set(SHARE_OFFSET.REQUEST_REASON, offset.grounds.reason)
                    .set(SHARE_OFFSET.REQUESTED_BY, offset.requestedBy)
                    .set(SHARE_OFFSET.REQUESTED_AT, now)
                    .set(SHARE_OFFSET.CREATED_AT, now)
                    .set(SHARE_OFFSET.CREATED_BY, offset.requestedBy)
                    .set(SHARE_OFFSET.UPDATED_AT, now)
                    .set(SHARE_OFFSET.UPDATED_BY, offset.requestedBy)
                    .returning(SHARE_OFFSET.ID)
                    .fetchSingle()
                    .id,
            )
        return checkNotNull(find(organisationId, id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): ShareOffset? =
        dsl
            .selectOffsets(organisationId, SHARE_OFFSET.ID.eq(id))
            .fetchOne { it.toShareOffset() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): ShareOffset? =
        dsl
            .selectOffsets(organisationId, SHARE_OFFSET.ID.eq(id))
            .forUpdate()
            .of(SHARE_OFFSET)
            .fetchOne { it.toShareOffset() }

    override fun decide(
        offset: ShareOffset,
        to: ShareRequestStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean {
        val now = DSL.currentOffsetDateTime()
        val selfApproved = to == ShareRequestStatus.APPROVED && offset.requestedBy == actorId
        return dsl
            .update(SHARE_OFFSET)
            .set(SHARE_OFFSET.STATUS, to.name)
            .set(SHARE_OFFSET.DECIDED_BY, actorId)
            .set(SHARE_OFFSET.DECIDED_AT, now)
            .set(SHARE_OFFSET.DECISION_REASON, reason)
            .set(SHARE_OFFSET.SELF_APPROVED, selfApproved)
            .set(SHARE_OFFSET.UPDATED_AT, now)
            .set(SHARE_OFFSET.UPDATED_BY, actorId)
            .set(SHARE_OFFSET.ROW_VERSION, SHARE_OFFSET.ROW_VERSION.plus(1))
            .where(SHARE_OFFSET.ORGANISATION_ID.eq(offset.organisationId))
            .and(SHARE_OFFSET.ID.eq(offset.id))
            .and(SHARE_OFFSET.STATUS.eq(ShareRequestStatus.PENDING.name))
            .execute() == 1
    }

    override fun page(
        organisationId: UUID,
        status: ShareRequestStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): SharePage<ShareOffset> {
        val matches =
            visibleShareAccounts(visibleBranchIds)
                .and(status?.let { SHARE_OFFSET.STATUS.eq(it.name) } ?: DSL.noCondition())
        val select = dsl.selectOffsets(organisationId, matches)
        return SharePage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(SHARE_OFFSET.REQUESTED_AT.desc(), SHARE_OFFSET.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toShareOffset() },
        )
    }

    private fun Set<UUID>.toJson(): JSONB =
        JSONB.jsonb(sorted().joinToString(",", "[", "]") { "\"$it\"" })
}

/** Offsets with their account, scoped to one tenant. */
internal fun DSLContext.selectOffsets(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        SHARE_OFFSET.asterisk(),
        SHARE_ACCOUNT.ACCOUNT_NUMBER,
        SHARE_ACCOUNT.MEMBER_ID,
        SHARE_ACCOUNT.BRANCH_ID,
        SHARE_PRODUCT.CURRENCY_CODE,
    ).from(SHARE_OFFSET)
        .join(SHARE_ACCOUNT)
        .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_OFFSET.ORGANISATION_ID))
        .and(SHARE_ACCOUNT.ID.eq(SHARE_OFFSET.SHARE_ACCOUNT_ID))
        .join(SHARE_PRODUCT)
        .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
        .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
        .where(SHARE_OFFSET.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The offset a row of [selectOffsets] holds. */
internal fun Record.toShareOffset() =
    ShareOffset(
        id = checkNotNull(get(SHARE_OFFSET.ID)),
        organisationId = checkNotNull(get(SHARE_OFFSET.ORGANISATION_ID)),
        shareAccountId = checkNotNull(get(SHARE_OFFSET.SHARE_ACCOUNT_ID)),
        accountNumber = checkNotNull(get(SHARE_ACCOUNT.ACCOUNT_NUMBER)),
        memberId = checkNotNull(get(SHARE_ACCOUNT.MEMBER_ID)),
        branchId = checkNotNull(get(SHARE_ACCOUNT.BRANCH_ID)),
        grounds =
            ShareOffsetGrounds(
                kind = ShareOffsetKind.valueOf(checkNotNull(get(SHARE_OFFSET.OFFSET_KIND))),
                loanReference = checkNotNull(get(SHARE_OFFSET.LOAN_REFERENCE)),
                noticeGivenOn = checkNotNull(get(SHARE_OFFSET.NOTICE_GIVEN_ON)),
                approvingOfficers =
                    UUID_TEXT
                        .findAll(checkNotNull(get(SHARE_OFFSET.APPROVING_OFFICERS)).data())
                        .map { UUID.fromString(it.value) }
                        .toSet(),
                reason = checkNotNull(get(SHARE_OFFSET.REQUEST_REASON)),
            ),
        amount = checkNotNull(get(SHARE_OFFSET.AMOUNT)),
        currencyCode = checkNotNull(get(SHARE_PRODUCT.CURRENCY_CODE)),
        status = ShareRequestStatus.valueOf(checkNotNull(get(SHARE_OFFSET.STATUS))),
        requestedBy = checkNotNull(get(SHARE_OFFSET.REQUESTED_BY)),
        requestedAt = checkNotNull(get(SHARE_OFFSET.REQUESTED_AT)).toInstant(),
        decidedBy = get(SHARE_OFFSET.DECIDED_BY),
        decidedAt = get(SHARE_OFFSET.DECIDED_AT)?.toInstant(),
        decisionReason = get(SHARE_OFFSET.DECISION_REASON),
        selfApproved = checkNotNull(get(SHARE_OFFSET.SELF_APPROVED)),
        rowVersion = checkNotNull(get(SHARE_OFFSET.ROW_VERSION)),
    )

private val UUID_TEXT = Regex("[0-9a-f-]{36}")
