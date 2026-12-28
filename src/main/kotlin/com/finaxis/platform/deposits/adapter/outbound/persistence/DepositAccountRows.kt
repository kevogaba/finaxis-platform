package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTarget
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.HeldMoney
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.jooq.tables.records.DepositMovementRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.util.UUID

private val REVERSED_BY = DEPOSIT_MOVEMENT.`as`("reversed_by")
private val PLEDGED =
    heldOfAccount(DEPOSIT_HOLD.HOLD_KIND.ne(DepositHoldKind.LEGAL.name), "pledged")
private val ORDERED =
    heldOfAccount(DEPOSIT_HOLD.HOLD_KIND.eq(DepositHoldKind.LEGAL.name), "ordered")

private val TERM_RUNNING =
    DSL
        .field(
            DSL.exists(
                DSL
                    .selectOne()
                    .from(DEPOSIT_TERM)
                    .where(DEPOSIT_TERM.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                    .and(DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name)),
            ),
        ).`as`("term_running")

/** What the `ACTIVE` holds of [kinds] add up to for the account of the row. */
private fun heldOfAccount(
    kinds: Condition,
    alias: String,
): Field<BigDecimal> =
    DSL
        .field(
            DSL
                .select(DSL.coalesce(DSL.sum(DEPOSIT_HOLD.AMOUNT), DSL.inline(BigDecimal.ZERO)))
                .from(DEPOSIT_HOLD)
                .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .and(DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name))
                .and(kinds),
        ).`as`(alias)

/** Accounts with their product and balance, scoped to one tenant; their envelopes stay behind. */
internal fun DSLContext.selectDepositAccounts(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        DEPOSIT_ACCOUNT.ID,
        DEPOSIT_ACCOUNT.ORGANISATION_ID,
        DEPOSIT_ACCOUNT.MEMBER_ID,
        DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID,
        DEPOSIT_ACCOUNT.DEPOSIT_FAMILY,
        DEPOSIT_ACCOUNT.BRANCH_ID,
        DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
        DEPOSIT_ACCOUNT.NAME,
        DEPOSIT_ACCOUNT.TARGET_AMOUNT,
        DEPOSIT_ACCOUNT.TARGET_ON,
        DEPOSIT_ACCOUNT.INTEREST_ROUTE,
        DEPOSIT_ACCOUNT.STATUS,
        DEPOSIT_ACCOUNT.OPENED_ON,
        DEPOSIT_ACCOUNT.DORMANT_SINCE,
        DEPOSIT_ACCOUNT.CLOSED_ON,
        DEPOSIT_ACCOUNT.ROW_VERSION,
        DEPOSIT_PRODUCT.CODE,
        DEPOSIT_PRODUCT.NAME,
        DEPOSIT_PRODUCT.PRODUCT_TYPE,
        DEPOSIT_PRODUCT.CURRENCY_CODE,
        DEPOSIT_BALANCE.LEDGER_BALANCE,
        DEPOSIT_BALANCE.ACCRUED_INTEREST,
        DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON,
        PLEDGED,
        ORDERED,
        TERM_RUNNING,
    ).from(DEPOSIT_ACCOUNT)
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .join(DEPOSIT_BALANCE)
        .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
        .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The account a row of [selectDepositAccounts] holds. */
internal fun Record.toDepositAccount() =
    DepositAccount(
        id = checkNotNull(get(DEPOSIT_ACCOUNT.ID)),
        organisationId = checkNotNull(get(DEPOSIT_ACCOUNT.ORGANISATION_ID)),
        memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
        depositProductId = checkNotNull(get(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID)),
        family = DepositFamily.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY))),
        productCode = checkNotNull(get(DEPOSIT_PRODUCT.CODE)),
        productName = checkNotNull(get(DEPOSIT_PRODUCT.NAME)),
        productType = DepositProductType.valueOf(checkNotNull(get(DEPOSIT_PRODUCT.PRODUCT_TYPE))),
        currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
        branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
        accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
        name = get(DEPOSIT_ACCOUNT.NAME),
        target =
            get(DEPOSIT_ACCOUNT.TARGET_AMOUNT)?.let {
                DepositTarget(it, checkNotNull(get(DEPOSIT_ACCOUNT.TARGET_ON)))
            },
        interestRoute = get(DEPOSIT_ACCOUNT.INTEREST_ROUTE)?.let(InterestRoute::valueOf),
        status = DepositAccountStatus.valueOf(checkNotNull(get(DEPOSIT_ACCOUNT.STATUS))),
        openedOn = checkNotNull(get(DEPOSIT_ACCOUNT.OPENED_ON)),
        dormantSince = get(DEPOSIT_ACCOUNT.DORMANT_SINCE),
        closedOn = get(DEPOSIT_ACCOUNT.CLOSED_ON),
        ledgerBalance = checkNotNull(get(DEPOSIT_BALANCE.LEDGER_BALANCE)),
        accruedInterest = checkNotNull(get(DEPOSIT_BALANCE.ACCRUED_INTEREST)),
        held = HeldMoney(checkNotNull(get(PLEDGED)), checkNotNull(get(ORDERED))),
        lastMemberActivityOn = get(DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON),
        termRunning = checkNotNull(get(TERM_RUNNING)),
        rowVersion = checkNotNull(get(DEPOSIT_ACCOUNT.ROW_VERSION)),
    )

/**
 * The one account that [condition] names, locked with its balance, or null. It is read again once
 * it is held: a statement that waited for the lock read the holds as they were before it waited.
 */
internal fun DSLContext.lockDepositAccount(
    organisationId: UUID,
    condition: Condition,
): DepositAccount? =
    selectDepositAccounts(organisationId, condition)
        .forUpdate()
        .of(DEPOSIT_ACCOUNT, DEPOSIT_BALANCE)
        .fetchOne(DEPOSIT_ACCOUNT.ID)
        ?.let { id ->
            selectDepositAccounts(organisationId, DEPOSIT_ACCOUNT.ID.eq(id))
                .fetchOne { it.toDepositAccount() }
        }

/** Movements, each with the movement that reversed it, scoped to one tenant. */
internal fun DSLContext.selectDepositMovements(
    organisationId: UUID,
    condition: Condition,
) = select(DEPOSIT_MOVEMENT, REVERSED_BY.ID)
    .from(DEPOSIT_MOVEMENT)
    .leftJoin(REVERSED_BY)
    .on(REVERSED_BY.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
    .and(REVERSED_BY.REVERSES_MOVEMENT_ID.eq(DEPOSIT_MOVEMENT.ID))
    .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
    .and(condition)

/** The movement [row] holds, reversed by [reversedBy] if at all. */
internal fun toDepositMovement(
    row: DepositMovementRecord,
    reversedBy: UUID?,
) = DepositMovement(
    id = checkNotNull(row.id),
    organisationId = checkNotNull(row.organisationId),
    depositAccountId = checkNotNull(row.depositAccountId),
    type = DepositMovementType.valueOf(checkNotNull(row.movementType)),
    amount = checkNotNull(row.amount),
    valueDate = checkNotNull(row.valueDate),
    sourceReference = checkNotNull(row.sourceReference),
    journalEntryId = checkNotNull(row.journalEntryId),
    reversesMovementId = row.reversesMovementId,
    reversedByMovementId = reversedBy,
    createdAt = checkNotNull(row.createdAt).toInstant(),
    createdBy = row.createdBy,
)

/** Restricts accounts to one family. */
internal fun FamilyScope.ofFamily(): Condition = DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq(family.name)

/** Restricts accounts to [branchIds]; null leaves every branch. */
internal fun visibleDepositAccounts(branchIds: Set<UUID>?): Condition =
    branchIds?.let { DEPOSIT_ACCOUNT.BRANCH_ID.`in`(it) } ?: DSL.noCondition()

/** Adds the movements of one journal, at most one of an account, to the balances they moved. */
internal fun DSLContext.addMovementsOf(
    organisationId: UUID,
    journalEntryId: UUID,
    actorId: UUID,
) {
    val interest = DSL.coalesce(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE, BigDecimal.ZERO)
    update(DEPOSIT_BALANCE)
        .set(
            DEPOSIT_BALANCE.LEDGER_BALANCE,
            DEPOSIT_BALANCE.LEDGER_BALANCE.plus(DEPOSIT_MOVEMENT.AMOUNT),
        ).set(
            DEPOSIT_BALANCE.ACCRUED_INTEREST,
            DEPOSIT_BALANCE.ACCRUED_INTEREST.plus(interest),
        ).set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, DEPOSIT_MOVEMENT.ID)
        .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
        .set(DEPOSIT_BALANCE.UPDATED_BY, actorId)
        .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
        .from(DEPOSIT_MOVEMENT)
        .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
        .and(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID.eq(journalEntryId))
        .and(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
        .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
        .execute()
}
