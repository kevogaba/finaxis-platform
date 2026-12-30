package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.leaving.DepositRefund
import com.finaxis.platform.deposits.application.leaving.DepositRefundStore
import com.finaxis.platform.deposits.application.leaving.NewDepositRefund
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.RefundStatus
import com.finaxis.platform.jooq.tables.records.DepositRefundRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_REFUND
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** `deposit_refund` (`V136`); tenant-scoped throughout. */
@Component
class JooqDepositRefundStore(
    private val dsl: DSLContext,
) : DepositRefundStore {
    override fun insert(refund: NewDepositRefund): DepositRefund {
        val now = DSL.currentOffsetDateTime()
        val organisationId = refund.account.organisationId
        val id =
            dsl
                .insertInto(DEPOSIT_REFUND)
                .set(DEPOSIT_REFUND.ORGANISATION_ID, organisationId)
                .set(DEPOSIT_REFUND.DEPOSIT_ACCOUNT_ID, refund.account.id)
                .set(DEPOSIT_REFUND.MEMBER_EXIT_ID, refund.memberExitId)
                .set(DEPOSIT_REFUND.MEMBER_RELATED_PARTY_ID, refund.nomineeId)
                .set(DEPOSIT_REFUND.MOVEMENT_ID, refund.movementId)
                .set(DEPOSIT_REFUND.AMOUNT, refund.amount)
                .set(DEPOSIT_REFUND.STATUS, RefundStatus.SENT.name)
                .set(DEPOSIT_REFUND.CREATED_AT, now)
                .set(DEPOSIT_REFUND.CREATED_BY, refund.actorId)
                .set(DEPOSIT_REFUND.UPDATED_AT, now)
                .set(DEPOSIT_REFUND.UPDATED_BY, refund.actorId)
                .returning(DEPOSIT_REFUND.ID)
                .fetchSingle()
                .id
        return checkNotNull(find(organisationId, checkNotNull(id)))
    }

    override fun owe(
        refund: DepositRefund,
        actorId: UUID,
    ): DepositRefund = move(refund, RefundStatus.OWED, refund.attempt, actorId)

    override fun sendAgain(
        refund: DepositRefund,
        actorId: UUID,
    ): DepositRefund = move(refund, RefundStatus.SENT, refund.attempt + 1, actorId)

    private fun move(
        refund: DepositRefund,
        to: RefundStatus,
        attempt: Int,
        actorId: UUID,
    ): DepositRefund {
        val moved =
            dsl
                .update(DEPOSIT_REFUND)
                .set(DEPOSIT_REFUND.STATUS, to.name)
                .set(DEPOSIT_REFUND.ATTEMPT, attempt)
                .set(DEPOSIT_REFUND.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_REFUND.UPDATED_BY, actorId)
                .set(DEPOSIT_REFUND.ROW_VERSION, DEPOSIT_REFUND.ROW_VERSION.plus(1))
                .where(DEPOSIT_REFUND.ORGANISATION_ID.eq(refund.organisationId))
                .and(DEPOSIT_REFUND.ID.eq(refund.id))
                .and(DEPOSIT_REFUND.STATUS.eq(refund.status.name))
                .execute()
        check(moved == 1 && to != refund.status) { "The locked refund was not changed." }
        return checkNotNull(find(refund.organisationId, refund.id))
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): DepositRefund? = select(organisationId, DEPOSIT_REFUND.ID.eq(id)).fetchOne { it.toRow() }

    override fun lock(
        organisationId: UUID,
        id: UUID,
    ): DepositRefund? =
        select(organisationId, DEPOSIT_REFUND.ID.eq(id))
            .forUpdate()
            .of(DEPOSIT_REFUND)
            .fetchOne { it.toRow() }

    override fun page(
        scope: FamilyScope,
        status: RefundStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositRefund> {
        val condition =
            DEPOSIT_ACCOUNT.DEPOSIT_FAMILY
                .eq(scope.family.name)
                .and(visibleDepositAccounts(visibleBranchIds))
                .and(status?.let { DEPOSIT_REFUND.STATUS.eq(it.name) } ?: DSL.noCondition())
        return DepositPage(
            totalItems = dsl.fetchCount(select(scope.organisationId, condition)).toLong(),
            items =
                select(scope.organisationId, condition)
                    .orderBy(DEPOSIT_REFUND.ID.desc())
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
            DEPOSIT_REFUND,
            DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
            DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
            DEPOSIT_ACCOUNT.MEMBER_ID,
            DEPOSIT_ACCOUNT.BRANCH_ID,
            DEPOSIT_PRODUCT.CURRENCY_CODE,
        ).from(DEPOSIT_REFUND)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_REFUND.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_REFUND.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(DEPOSIT_REFUND.ORGANISATION_ID.eq(organisationId))
        .and(condition)

    private fun Record.toRow(): DepositRefund {
        val row = checkNotNull(get(0, DepositRefundRecord::class.java))
        return DepositRefund(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            depositAccountId = checkNotNull(row.depositAccountId),
            accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
            family = DepositFamily.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY))),
            memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
            branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
            currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
            status = RefundStatus.valueOf(checkNotNull(row.status)),
            memberExitId = checkNotNull(row.memberExitId),
            nomineeId = row.memberRelatedPartyId,
            movementId = checkNotNull(row.movementId),
            amount = checkNotNull(row.amount),
            attempt = checkNotNull(row.attempt),
            createdAt = checkNotNull(row.createdAt).toInstant(),
            rowVersion = checkNotNull(row.rowVersion),
        )
    }
}
