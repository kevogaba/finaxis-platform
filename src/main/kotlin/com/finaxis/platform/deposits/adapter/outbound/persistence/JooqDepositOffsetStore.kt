package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.leaving.DepositOffset
import com.finaxis.platform.deposits.application.leaving.DepositOffsetStore
import com.finaxis.platform.deposits.application.leaving.NewDepositOffset
import com.finaxis.platform.deposits.application.leaving.OffsetDecision
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.OffsetPart
import com.finaxis.platform.deposits.domain.OffsetStatus
import com.finaxis.platform.jooq.tables.records.DepositOffsetRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_OFFSET
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** `deposit_offset` (`V136`); tenant-scoped throughout. */
@Component
class JooqDepositOffsetStore(
    private val dsl: DSLContext,
) : DepositOffsetStore {
    override fun insert(offset: NewDepositOffset): DepositOffset? {
        val now = DSL.currentOffsetDateTime()
        val organisationId = offset.account.organisationId
        return dsl
            .insertInto(DEPOSIT_OFFSET)
            .set(DEPOSIT_OFFSET.ORGANISATION_ID, organisationId)
            .set(DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID, offset.account.id)
            .set(DEPOSIT_OFFSET.OBLIGATION_REFERENCE, offset.obligationReference)
            .set(DEPOSIT_OFFSET.REQUESTED_AMOUNT, offset.amount)
            .set(DEPOSIT_OFFSET.NOTICE_GIVEN_ON, offset.noticeGivenOn)
            .set(DEPOSIT_OFFSET.STATUS, OffsetStatus.PENDING.name)
            .set(DEPOSIT_OFFSET.REQUEST_REASON, offset.reason)
            .set(DEPOSIT_OFFSET.REQUESTED_BY, offset.requestedBy)
            .set(DEPOSIT_OFFSET.REQUESTED_AT, now)
            .set(DEPOSIT_OFFSET.CREATED_AT, now)
            .set(DEPOSIT_OFFSET.CREATED_BY, offset.requestedBy)
            .set(DEPOSIT_OFFSET.UPDATED_AT, now)
            .set(DEPOSIT_OFFSET.UPDATED_BY, offset.requestedBy)
            .onConflictDoNothing()
            .returning(DEPOSIT_OFFSET.ID)
            .fetchOne()
            ?.id
            ?.let { find(organisationId, it) }
    }

    override fun approve(
        offset: DepositOffset,
        parts: Map<OffsetPart, BigDecimal>,
        actorId: UUID,
    ): DepositOffset = decide(offset, OffsetStatus.APPROVED, actorId, null, parts)

    override fun close(
        offset: DepositOffset,
        to: OffsetStatus,
        actorId: UUID,
        reason: String?,
    ): DepositOffset = decide(offset, to, actorId, reason, emptyMap())

    private fun decide(
        offset: DepositOffset,
        to: OffsetStatus,
        actorId: UUID,
        reason: String?,
        parts: Map<OffsetPart, BigDecimal>,
    ): DepositOffset {
        val now = DSL.currentOffsetDateTime()
        val decided =
            dsl
                .update(DEPOSIT_OFFSET)
                .set(DEPOSIT_OFFSET.STATUS, to.name)
                .set(DEPOSIT_OFFSET.PRINCIPAL_AMOUNT, parts[OffsetPart.PRINCIPAL])
                .set(DEPOSIT_OFFSET.INTEREST_AMOUNT, parts[OffsetPart.INTEREST])
                .set(DEPOSIT_OFFSET.FEES_AMOUNT, parts[OffsetPart.FEES])
                .set(DEPOSIT_OFFSET.DECIDED_BY, actorId)
                .set(DEPOSIT_OFFSET.DECIDED_AT, now)
                .set(DEPOSIT_OFFSET.DECISION_REASON, reason)
                .set(
                    DEPOSIT_OFFSET.SELF_APPROVED,
                    to == OffsetStatus.APPROVED && actorId == offset.requestedBy,
                ).set(DEPOSIT_OFFSET.UPDATED_AT, now)
                .set(DEPOSIT_OFFSET.UPDATED_BY, actorId)
                .set(DEPOSIT_OFFSET.ROW_VERSION, DEPOSIT_OFFSET.ROW_VERSION.plus(1))
                .where(DEPOSIT_OFFSET.ORGANISATION_ID.eq(offset.organisationId))
                .and(DEPOSIT_OFFSET.ID.eq(offset.id))
                .and(DEPOSIT_OFFSET.STATUS.eq(OffsetStatus.PENDING.name))
                .execute()
        check(decided == 1) { "The locked offset was not pending." }
        return checkNotNull(find(offset.organisationId, offset.id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): DepositOffset? = select(organisationId, DEPOSIT_OFFSET.ID.eq(id)).fetchOne { it.toRow() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): DepositOffset? =
        select(organisationId, DEPOSIT_OFFSET.ID.eq(id))
            .forUpdate()
            .of(DEPOSIT_OFFSET)
            .fetchOne { it.toRow() }

    override fun page(
        scope: FamilyScope,
        status: OffsetStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositOffset> {
        val condition =
            DEPOSIT_ACCOUNT.DEPOSIT_FAMILY
                .eq(scope.family.name)
                .and(visibleDepositAccounts(visibleBranchIds))
                .and(status?.let { DEPOSIT_OFFSET.STATUS.eq(it.name) } ?: DSL.noCondition())
        return DepositPage(
            totalItems = dsl.fetchCount(select(scope.organisationId, condition)).toLong(),
            items =
                select(scope.organisationId, condition)
                    .orderBy(DEPOSIT_OFFSET.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toRow() },
        )
    }

    private fun select(
        organisationId: UUID,
        condition: Condition,
    ) = dsl
        .select(
            DEPOSIT_OFFSET,
            DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
            DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
            DEPOSIT_ACCOUNT.MEMBER_ID,
            DEPOSIT_ACCOUNT.BRANCH_ID,
            DEPOSIT_PRODUCT.CURRENCY_CODE,
        ).from(DEPOSIT_OFFSET)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_OFFSET.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_OFFSET.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(DEPOSIT_OFFSET.ORGANISATION_ID.eq(organisationId))
        .and(condition)

    private fun Record.toRow(): DepositOffset {
        val row = checkNotNull(get(0, DepositOffsetRecord::class.java))
        return DepositOffset(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            depositAccountId = checkNotNull(row.depositAccountId),
            accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
            family = DepositFamily.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY))),
            memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
            branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
            currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
            status = OffsetStatus.valueOf(checkNotNull(row.status)),
            obligationReference = checkNotNull(row.obligationReference),
            amount = checkNotNull(row.requestedAmount),
            parts =
                buildMap {
                    row.principalAmount?.let { put(OffsetPart.PRINCIPAL, it) }
                    row.interestAmount?.let { put(OffsetPart.INTEREST, it) }
                    row.feesAmount?.let { put(OffsetPart.FEES, it) }
                },
            noticeGivenOn = checkNotNull(row.noticeGivenOn),
            requestReason = checkNotNull(row.requestReason),
            requestedBy = checkNotNull(row.requestedBy),
            requestedAt = checkNotNull(row.requestedAt).toInstant(),
            decision =
                row.decidedBy?.let {
                    OffsetDecision(
                        by = it,
                        at = checkNotNull(row.decidedAt).toInstant(),
                        reason = row.decisionReason,
                        selfApproved = checkNotNull(row.selfApproved),
                    )
                },
            rowVersion = checkNotNull(row.rowVersion),
        )
    }
}
