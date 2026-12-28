package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.account.DepositPositionStore
import com.finaxis.platform.deposits.application.account.NewDepositMovement
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** The deposit sub-ledger's writes (`V127`); tenant-scoped throughout. */
@Component
class JooqDepositPositionStore(
    private val dsl: DSLContext,
) : DepositPositionStore {
    override fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): DepositAccount? = dsl.lockDepositAccount(organisationId, DEPOSIT_ACCOUNT.ID.eq(accountId))

    override fun lockAccountOf(
        organisationId: UUID,
        memberId: UUID,
        productId: UUID,
    ): DepositAccount? =
        dsl
            .select(DEPOSIT_ACCOUNT.ID)
            .from(DEPOSIT_ACCOUNT)
            .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(memberId))
            .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(productId))
            .orderBy(DEPOSIT_ACCOUNT.ID)
            .limit(1)
            .fetchOne(DEPOSIT_ACCOUNT.ID)
            ?.let { lockAccount(organisationId, it) }

    override fun movementBySource(
        account: DepositAccount,
        sourceReference: String,
    ): DepositMovement? =
        movement(
            account.organisationId,
            DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID
                .eq(account.id)
                .and(DEPOSIT_MOVEMENT.SOURCE_REFERENCE.eq(sourceReference)),
        )

    override fun undoableBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): DepositMovement? =
        movement(
            organisationId,
            DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID
                .eq(journalEntryId)
                .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.`in`(UNDOABLE)),
        )

    override fun memberOf(
        organisationId: UUID,
        accountId: UUID,
    ): UUID =
        checkNotNull(
            dsl
                .select(DEPOSIT_ACCOUNT.MEMBER_ID)
                .from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.ID.eq(accountId))
                .fetchSingle()
                .value1(),
        )

    override fun apply(
        account: DepositAccount,
        movement: NewDepositMovement,
    ): DepositMovement {
        val row =
            dsl
                .insertInto(DEPOSIT_MOVEMENT)
                .set(DEPOSIT_MOVEMENT.ORGANISATION_ID, account.organisationId)
                .set(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, account.id)
                .set(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY, account.family.name)
                .set(DEPOSIT_MOVEMENT.MOVEMENT_TYPE, movement.type.name)
                .set(DEPOSIT_MOVEMENT.AMOUNT, movement.amount)
                .set(DEPOSIT_MOVEMENT.VALUE_DATE, movement.valueDate)
                .set(DEPOSIT_MOVEMENT.SOURCE_REFERENCE, movement.sourceReference)
                .set(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID, movement.journalEntryId)
                .set(DEPOSIT_MOVEMENT.REVERSES_MOVEMENT_ID, movement.reversesMovementId)
                .set(DEPOSIT_MOVEMENT.CREATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_MOVEMENT.CREATED_BY, movement.actorId)
                .returning()
                .fetchSingle()
        val applied = toDepositMovement(row, reversedBy = null)
        // What the system does alone, such as a standing order, is no sign of the member (N10).
        val byMember = movement.type.byMember && movement.actorId != SystemActor.ID
        val activity = DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON
        val updated =
            dsl
                .update(DEPOSIT_BALANCE)
                .set(
                    DEPOSIT_BALANCE.LEDGER_BALANCE,
                    DEPOSIT_BALANCE.LEDGER_BALANCE.plus(movement.amount),
                ).set(
                    activity,
                    if (byMember) DSL.`val`(movement.valueDate) else activity,
                ).set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, applied.id)
                .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(DEPOSIT_BALANCE.UPDATED_BY, movement.actorId)
                .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
                .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(account.organisationId))
                .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account.id))
                .execute()
        check(updated == 1) { "The deposit account has no balance row." }
        return applied
    }

    private fun movement(
        organisationId: UUID,
        condition: Condition,
    ): DepositMovement? =
        dsl
            .selectDepositMovements(organisationId, condition)
            .fetchOne { toDepositMovement(it.value1(), it.value2()) }

    private companion object {
        val UNDOABLE = listOf(DepositMovementType.CREDIT.name, DepositMovementType.WITHDRAWAL.name)
    }
}
