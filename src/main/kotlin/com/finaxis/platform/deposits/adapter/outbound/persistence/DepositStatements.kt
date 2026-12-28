package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.accounting.SubledgerMovementPage
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.SubledgerStatementQuery
import com.finaxis.platform.common.persistence.SnapshotRowVisibility
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * States an account of [policy]'s family to accounting's statement contract (#594), from the
 * movements of that family alone: the number of an account of the other one has nothing to state.
 * The position's reference is the account number, which every deposit journal carries.
 *
 * There is no checkpoint: the opening balance is the sum of the account's own movements, one range
 * of `idx_deposit_movement_account_date`. Amounts are negated, because a member's deposits are a
 * credit. A movement's narrative is its type. The caller holds the transaction to one snapshot
 * (`SubledgerStatementReader`).
 */
abstract class DepositStatements(
    private val policy: FamilyPolicy,
    private val dsl: DSLContext,
) : SubledgerStatementProvider {
    override fun supports(kind: ControlSubledgerKind) = kind == policy.controlKind

    override fun openingBalanceAt(
        position: SubledgerPosition,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): BigDecimal =
        dsl
            .select(DSL.coalesce(DSL.sum(DEPOSIT_MOVEMENT.AMOUNT), BigDecimal.ZERO))
            .from(DEPOSIT_MOVEMENT)
            .where(movementsOf(position, branchId))
            .and(DEPOSIT_MOVEMENT.VALUE_DATE.le(asOfDate))
            .fetchSingle()
            .value1()
            .negate()

    override fun movements(query: SubledgerStatementQuery): SubledgerMovementPage {
        val pageSize = requireNotNull(query.pageSize) { "The statement reader sets a page size." }
        val account = accountOf(query.position) ?: return SubledgerMovementPage(emptyList(), null)
        val fetched =
            dsl
                .selectFrom(DEPOSIT_MOVEMENT)
                .where(movementsOf(query.position, query.branchId))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.between(query.fromDate, query.toDate))
                .and(query.cursor?.let { PLACE.gt(it.place()) } ?: DSL.noCondition())
                .orderBy(DEPOSIT_MOVEMENT.VALUE_DATE, DEPOSIT_MOVEMENT.ID)
                // One more than the page, to know whether another follows.
                .limit(pageSize + 1)
                .fetch {
                    SubledgerMovement(
                        movementId = checkNotNull(it.id),
                        postingDate = checkNotNull(it.valueDate),
                        signedAmount = checkNotNull(it.amount).negate(),
                        currencyCode = account.currencyCode,
                        narrative = it.movementType,
                        branchId = account.branchId,
                        journalEntryId = it.journalEntryId,
                    )
                }
        val page = fetched.take(pageSize)
        return SubledgerMovementPage(
            movements = page,
            nextCursor =
                page.lastOrNull().takeIf { fetched.size > pageSize }?.let {
                    SubledgerStatementCursor(it.postingDate, it.movementId)
                },
        )
    }

    override fun currentWatermark(): String =
        checkNotNull(dsl.fetchValue(SnapshotRowVisibility.LIVE_SNAPSHOT))

    override fun recordedBehindConsumedRange(
        position: SubledgerPosition,
        branchId: UUID?,
        cursor: SubledgerStatementCursor,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(DEPOSIT_MOVEMENT)
                .where(movementsOf(position, branchId))
                .and(PLACE.le(cursor.place()))
                .and(SnapshotRowVisibility.notVisibleIn(cursor.recordedThrough)),
        )

    /** The account is a subquery, not a join, so that `xmin` is the movement's own. */
    private fun movementsOf(
        position: SubledgerPosition,
        branchId: UUID?,
    ): Condition =
        DEPOSIT_MOVEMENT.ORGANISATION_ID
            .eq(position.organisationId)
            .and(
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(
                    dsl
                        .select(DEPOSIT_ACCOUNT.ID)
                        .from(DEPOSIT_ACCOUNT)
                        .where(stated(position))
                        .and(branchId?.let(DEPOSIT_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition()),
                ),
            )

    private fun accountOf(position: SubledgerPosition): StatedAccount? =
        dsl
            .select(DEPOSIT_ACCOUNT.BRANCH_ID, DEPOSIT_PRODUCT.CURRENCY_CODE)
            .from(DEPOSIT_ACCOUNT)
            .join(DEPOSIT_PRODUCT)
            .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
            .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
            .where(stated(position))
            .fetchOne { StatedAccount(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    private fun stated(position: SubledgerPosition): Condition =
        DEPOSIT_ACCOUNT.ORGANISATION_ID
            .eq(position.organisationId)
            .and(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq(policy.family.name))
            .and(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER.eq(position.reference))

    private fun SubledgerStatementCursor.place() = DSL.row(postingDate, movementId)

    private data class StatedAccount(
        val branchId: UUID,
        val currencyCode: String,
    )

    private companion object {
        val PLACE = DSL.row(DEPOSIT_MOVEMENT.VALUE_DATE, DEPOSIT_MOVEMENT.ID)
    }
}

/** The statements of the non-withdrawable deposits. */
@Component
class BosaDepositStatements(
    dsl: DSLContext,
) : DepositStatements(BosaPolicy, dsl) {
    override val providerName = "member-deposits"
}

/** The statements of the withdrawable savings. */
@Component
class SavingsDepositStatements(
    dsl: DSLContext,
) : DepositStatements(SavingsPolicy, dsl) {
    override val providerName = "savings-deposits"
}
