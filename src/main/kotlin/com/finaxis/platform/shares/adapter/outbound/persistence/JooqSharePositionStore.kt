package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.account.NewShareAccount
import com.finaxis.platform.shares.application.account.NewShareMovement
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.application.account.SharePositionStore
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareMovementType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The share sub-ledger's writes (`V102`); tenant-scoped throughout. */
@Component
class JooqSharePositionStore(
    private val dsl: DSLContext,
) : SharePositionStore {
    override fun lockTotal(
        organisationId: UUID,
        currencyCode: String,
        actorId: UUID,
    ): BigDecimal {
        val now = DSL.currentOffsetDateTime()
        dsl
            .insertInto(SHARE_CAPITAL_TOTAL)
            .set(SHARE_CAPITAL_TOTAL.ORGANISATION_ID, organisationId)
            .set(SHARE_CAPITAL_TOTAL.CURRENCY_CODE, currencyCode)
            .set(SHARE_CAPITAL_TOTAL.PAID_AMOUNT, BigDecimal.ZERO)
            .set(SHARE_CAPITAL_TOTAL.CREATED_AT, now)
            .set(SHARE_CAPITAL_TOTAL.CREATED_BY, actorId)
            .set(SHARE_CAPITAL_TOTAL.UPDATED_AT, now)
            .set(SHARE_CAPITAL_TOTAL.UPDATED_BY, actorId)
            .onConflictDoNothing()
            .execute()
        return checkNotNull(
            dsl
                .select(SHARE_CAPITAL_TOTAL.PAID_AMOUNT)
                .from(SHARE_CAPITAL_TOTAL)
                .where(SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_CAPITAL_TOTAL.CURRENCY_CODE.eq(currencyCode))
                .forUpdate()
                .fetchSingle()
                .value1(),
        )
    }

    override fun lockAccountsOf(
        organisationId: UUID,
        shareProductId: UUID,
        memberIds: Set<UUID>,
    ): List<ShareAccount> =
        dsl
            .selectAccounts(
                organisationId,
                SHARE_ACCOUNT.SHARE_PRODUCT_ID
                    .eq(shareProductId)
                    .and(SHARE_ACCOUNT.MEMBER_ID.`in`(memberIds)),
            ).orderBy(SHARE_ACCOUNT.ID)
            .forUpdate()
            .of(SHARE_ACCOUNT, SHARE_BALANCE)
            .fetch { it.toShareAccount() }

    override fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): ShareAccount? = lock(organisationId, SHARE_ACCOUNT.ID.eq(accountId))

    override fun open(account: NewShareAccount): ShareAccount {
        val now = DSL.currentOffsetDateTime()
        val id =
            checkNotNull(
                dsl
                    .insertInto(SHARE_ACCOUNT)
                    .set(SHARE_ACCOUNT.ORGANISATION_ID, account.organisationId)
                    .set(SHARE_ACCOUNT.MEMBER_ID, account.memberId)
                    .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, account.shareProductId)
                    .set(SHARE_ACCOUNT.BRANCH_ID, account.branchId)
                    .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, account.accountNumber)
                    .set(SHARE_ACCOUNT.STATUS, ShareAccountStatus.OPEN.name)
                    .set(SHARE_ACCOUNT.OPENED_ON, account.openedOn)
                    .set(SHARE_ACCOUNT.CREATED_AT, now)
                    .set(SHARE_ACCOUNT.CREATED_BY, account.openedBy)
                    .set(SHARE_ACCOUNT.UPDATED_AT, now)
                    .set(SHARE_ACCOUNT.UPDATED_BY, account.openedBy)
                    .returning(SHARE_ACCOUNT.ID)
                    .fetchSingle()
                    .id,
            )
        dsl
            .insertInto(SHARE_BALANCE)
            .set(SHARE_BALANCE.SHARE_ACCOUNT_ID, id)
            .set(SHARE_BALANCE.ORGANISATION_ID, account.organisationId)
            .set(SHARE_BALANCE.PAID_AMOUNT, BigDecimal.ZERO)
            .set(SHARE_BALANCE.CREATED_AT, now)
            .set(SHARE_BALANCE.CREATED_BY, account.openedBy)
            .set(SHARE_BALANCE.UPDATED_AT, now)
            .set(SHARE_BALANCE.UPDATED_BY, account.openedBy)
            .execute()
        return checkNotNull(lockAccount(account.organisationId, id))
    }

    override fun heldBy(
        organisationId: UUID,
        memberId: UUID,
        currencyCode: String,
    ): BigDecimal =
        checkNotNull(
            dsl
                .select(DSL.coalesce(DSL.sum(SHARE_BALANCE.PAID_AMOUNT), BigDecimal.ZERO))
                .from(SHARE_BALANCE)
                .join(SHARE_ACCOUNT)
                .on(SHARE_ACCOUNT.ORGANISATION_ID.eq(SHARE_BALANCE.ORGANISATION_ID))
                .and(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
                .join(SHARE_PRODUCT)
                .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
                .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
                .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_ACCOUNT.MEMBER_ID.eq(memberId))
                .and(SHARE_PRODUCT.CURRENCY_CODE.eq(currencyCode))
                .fetchSingle()
                .value1(),
        )

    override fun heldThroughout(
        account: ShareAccount,
        since: LocalDate,
    ): BigDecimal {
        val ofAccount =
            SHARE_MOVEMENT.ORGANISATION_ID
                .eq(account.organisationId)
                .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account.id))
        val atStart =
            checkNotNull(
                dsl
                    .select(DSL.coalesce(DSL.sum(SHARE_MOVEMENT.AMOUNT), BigDecimal.ZERO))
                    .from(SHARE_MOVEMENT)
                    .where(ofAccount)
                    .and(SHARE_MOVEMENT.VALUE_DATE.le(since))
                    .fetchSingle()
                    .value1(),
            )
        val change =
            DSL
                .sum(SHARE_MOVEMENT.AMOUNT)
                .over()
                .orderBy(SHARE_MOVEMENT.VALUE_DATE, SHARE_MOVEMENT.ID)
                .`as`("change")
        val later =
            dsl
                .select(change)
                .from(SHARE_MOVEMENT)
                .where(ofAccount)
                .and(SHARE_MOVEMENT.VALUE_DATE.gt(since))
                .asTable("later")
        val lowestChange =
            dsl
                .select(DSL.min(later.field(change)))
                .from(later)
                .fetchSingle()
                .value1() ?: BigDecimal.ZERO
        return atStart + lowestChange.min(BigDecimal.ZERO)
    }

    override fun movementBySource(
        account: ShareAccount,
        sourceReference: String,
    ): ShareMovement? =
        dsl
            .selectMovements(
                account.organisationId,
                SHARE_MOVEMENT.SHARE_ACCOUNT_ID
                    .eq(account.id)
                    .and(SHARE_MOVEMENT.SOURCE_REFERENCE.eq(sourceReference)),
            ).fetchOne { toShareMovement(it.value1(), it.value2()) }

    override fun apply(
        account: ShareAccount,
        movement: NewShareMovement,
    ): ShareMovement {
        val row =
            dsl
                .insertInto(SHARE_MOVEMENT)
                .set(SHARE_MOVEMENT.ORGANISATION_ID, account.organisationId)
                .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account.id)
                .set(SHARE_MOVEMENT.MOVEMENT_TYPE, movement.type.name)
                .set(SHARE_MOVEMENT.AMOUNT, movement.amount)
                .set(SHARE_MOVEMENT.VALUE_DATE, movement.valueDate)
                .set(SHARE_MOVEMENT.SOURCE_REFERENCE, movement.sourceReference)
                .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, movement.journalEntryId)
                .set(SHARE_MOVEMENT.REVERSES_MOVEMENT_ID, movement.reversesMovementId)
                .set(SHARE_MOVEMENT.REASON, movement.reason)
                .set(SHARE_MOVEMENT.CREATED_AT, DSL.currentOffsetDateTime())
                .set(SHARE_MOVEMENT.CREATED_BY, movement.actorId)
                .returning()
                .fetchSingle()
        val applied = toShareMovement(row, reversedBy = null)
        moveBalance(account, applied, movement.actorId)
        moveTotal(account, applied, movement.actorId)
        if (account.shareClass == ShareClass.COMPULSORY) startBuildup(account, movement.actorId)
        return applied
    }

    private fun moveBalance(
        account: ShareAccount,
        movement: ShareMovement,
        actorId: UUID,
    ) {
        val updated =
            dsl
                .update(SHARE_BALANCE)
                .set(SHARE_BALANCE.PAID_AMOUNT, SHARE_BALANCE.PAID_AMOUNT.plus(movement.amount))
                .set(SHARE_BALANCE.LAST_MOVEMENT_ON, movement.valueDate)
                .set(SHARE_BALANCE.LAST_MOVEMENT_ID, movement.id)
                .set(SHARE_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(SHARE_BALANCE.UPDATED_BY, actorId)
                .set(SHARE_BALANCE.ROW_VERSION, SHARE_BALANCE.ROW_VERSION.plus(1))
                .where(SHARE_BALANCE.ORGANISATION_ID.eq(account.organisationId))
                .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(account.id))
                .execute()
        check(updated == 1) { "The share account has no balance row." }
    }

    private fun moveTotal(
        account: ShareAccount,
        movement: ShareMovement,
        actorId: UUID,
    ) {
        val total = SHARE_CAPITAL_TOTAL
        val updated =
            dsl
                .update(total)
                .set(total.PAID_AMOUNT, total.PAID_AMOUNT.plus(movement.amount))
                .set(total.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(total.UPDATED_BY, actorId)
                .set(total.ROW_VERSION, total.ROW_VERSION.plus(1))
                .where(total.ORGANISATION_ID.eq(account.organisationId))
                .and(total.CURRENCY_CODE.eq(account.currencyCode))
                .execute()
        check(updated == 1) { "The share total was not locked before the movement." }
    }

    /**
     * The build-up of a compulsory account counts from its first payment that still stands
     * (ADR 0064 S15), so reversing that payment moves the start on.
     */
    private fun startBuildup(
        account: ShareAccount,
        actorId: UUID,
    ) {
        val first = firstStandingInflow(account)
        dsl
            .update(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.BUILDUP_STARTS_ON, first)
            .set(SHARE_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_ACCOUNT.UPDATED_BY, actorId)
            .set(SHARE_ACCOUNT.ROW_VERSION, SHARE_ACCOUNT.ROW_VERSION.plus(1))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(account.organisationId))
            .and(SHARE_ACCOUNT.ID.eq(account.id))
            .and(SHARE_ACCOUNT.BUILDUP_STARTS_ON.isDistinctFrom(first))
            .execute()
    }

    private fun firstStandingInflow(account: ShareAccount): LocalDate? {
        val reversal = SHARE_MOVEMENT.`as`("reversal")
        return dsl
            .select(DSL.min(SHARE_MOVEMENT.VALUE_DATE))
            .from(SHARE_MOVEMENT)
            .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(account.organisationId))
            .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account.id))
            .and(SHARE_MOVEMENT.MOVEMENT_TYPE.`in`(INFLOWS))
            .andNotExists(
                dsl
                    .selectOne()
                    .from(reversal)
                    .where(reversal.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
                    .and(reversal.REVERSES_MOVEMENT_ID.eq(SHARE_MOVEMENT.ID)),
            ).fetchSingle()
            .value1()
    }

    private fun lock(
        organisationId: UUID,
        condition: Condition,
    ): ShareAccount? =
        dsl
            .selectAccounts(organisationId, condition)
            .forUpdate()
            .of(SHARE_ACCOUNT, SHARE_BALANCE)
            .fetchOne { it.toShareAccount() }

    private companion object {
        val INFLOWS = ShareMovementType.entries.filter { it.inflow }.map { it.name }
    }
}
