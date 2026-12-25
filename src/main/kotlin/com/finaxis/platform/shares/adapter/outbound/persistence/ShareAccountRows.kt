package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ShareMovementRecord
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareMovementType
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import java.util.UUID

private val REVERSED_BY = SHARE_MOVEMENT.`as`("reversed_by")

/** Accounts with their product and balance, scoped to one tenant. */
internal fun DSLContext.selectAccounts(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        SHARE_ACCOUNT.asterisk(),
        SHARE_PRODUCT.CODE,
        SHARE_PRODUCT.NAME,
        SHARE_PRODUCT.SHARE_CLASS,
        SHARE_PRODUCT.CURRENCY_CODE,
        SHARE_BALANCE.PAID_AMOUNT,
        SHARE_BALANCE.LAST_MOVEMENT_ON,
    ).from(SHARE_ACCOUNT)
        .join(SHARE_PRODUCT)
        .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
        .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
        .join(SHARE_BALANCE)
        .on(SHARE_BALANCE.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
        .and(SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(SHARE_ACCOUNT.ID))
        .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
        .and(condition)

/** The account a row of [selectAccounts] holds. */
internal fun Record.toShareAccount() =
    ShareAccount(
        id = checkNotNull(get(SHARE_ACCOUNT.ID)),
        organisationId = checkNotNull(get(SHARE_ACCOUNT.ORGANISATION_ID)),
        memberId = checkNotNull(get(SHARE_ACCOUNT.MEMBER_ID)),
        shareProductId = checkNotNull(get(SHARE_ACCOUNT.SHARE_PRODUCT_ID)),
        productCode = checkNotNull(get(SHARE_PRODUCT.CODE)),
        productName = checkNotNull(get(SHARE_PRODUCT.NAME)),
        shareClass = ShareClass.valueOf(checkNotNull(get(SHARE_PRODUCT.SHARE_CLASS))),
        currencyCode = checkNotNull(get(SHARE_PRODUCT.CURRENCY_CODE)),
        branchId = checkNotNull(get(SHARE_ACCOUNT.BRANCH_ID)),
        accountNumber = checkNotNull(get(SHARE_ACCOUNT.ACCOUNT_NUMBER)),
        status = ShareAccountStatus.valueOf(checkNotNull(get(SHARE_ACCOUNT.STATUS))),
        openedOn = checkNotNull(get(SHARE_ACCOUNT.OPENED_ON)),
        closedOn = get(SHARE_ACCOUNT.CLOSED_ON),
        paidAmount = checkNotNull(get(SHARE_BALANCE.PAID_AMOUNT)),
        lastMovementOn = get(SHARE_BALANCE.LAST_MOVEMENT_ON),
        rowVersion = checkNotNull(get(SHARE_ACCOUNT.ROW_VERSION)),
    )

/** Movements, each with the movement that reversed it, scoped to one tenant. */
internal fun DSLContext.selectMovements(
    organisationId: UUID,
    condition: Condition,
) = select(SHARE_MOVEMENT, REVERSED_BY.ID)
    .from(SHARE_MOVEMENT)
    .leftJoin(REVERSED_BY)
    .on(REVERSED_BY.ORGANISATION_ID.eq(SHARE_MOVEMENT.ORGANISATION_ID))
    .and(REVERSED_BY.REVERSES_MOVEMENT_ID.eq(SHARE_MOVEMENT.ID))
    .where(SHARE_MOVEMENT.ORGANISATION_ID.eq(organisationId))
    .and(condition)

/** The movement [row] holds, reversed by [reversedBy] if at all. */
internal fun toShareMovement(
    row: ShareMovementRecord,
    reversedBy: UUID?,
) = ShareMovement(
    id = checkNotNull(row.id),
    organisationId = checkNotNull(row.organisationId),
    shareAccountId = checkNotNull(row.shareAccountId),
    type = ShareMovementType.valueOf(checkNotNull(row.movementType)),
    amount = checkNotNull(row.amount),
    valueDate = checkNotNull(row.valueDate),
    sourceReference = checkNotNull(row.sourceReference),
    journalEntryId = checkNotNull(row.journalEntryId),
    reversesMovementId = row.reversesMovementId,
    reversedByMovementId = reversedBy,
    reason = row.reason,
    createdAt = checkNotNull(row.createdAt).toInstant(),
    createdBy = row.createdBy,
)

/** Restricts to [branchIds]; null leaves every branch. */
internal fun visibleShareAccounts(branchIds: Set<UUID>?): Condition =
    branchIds?.let { SHARE_ACCOUNT.BRANCH_ID.`in`(it) } ?: DSL.noCondition()
