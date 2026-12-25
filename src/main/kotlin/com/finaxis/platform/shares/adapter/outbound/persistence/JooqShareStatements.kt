package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerMovement
import com.finaxis.platform.accounting.SubledgerMovementPage
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementCursor
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.SubledgerStatementQuery
import com.finaxis.platform.common.persistence.SnapshotRowVisibility
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * States a share account to accounting's statement contract (#439), from the module's own
 * movements. The position's reference is the account number, which every share journal carries.
 *
 * There is no checkpoint: an account moves a few times a year, so its opening balance is the sum of
 * its own movements, one range of `idx_share_movement_account_date`. Amounts are negated, because a
 * member's shares are a credit. A movement's narrative is its type, never the reason a person
 * typed. The caller holds the transaction to one snapshot (`SubledgerStatementReader`).
 */
@Component
class JooqShareStatements(
    private val dsl: DSLContext,
) : SubledgerStatementProvider {
    override val providerName = "shares"

    override fun supports(kind: ControlSubledgerKind) = kind == ControlSubledgerKind.SHARE_CAPITAL

    override fun openingBalanceAt(
        position: SubledgerPosition,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): BigDecimal =
        dsl
            .select(DSL.coalesce(DSL.sum(SHARE_MOVEMENT.AMOUNT), BigDecimal.ZERO))
            .from(SHARE_MOVEMENT)
            .where(movementsOf(position, branchId))
            .and(SHARE_MOVEMENT.VALUE_DATE.le(asOfDate))
            .fetchSingle()
            .value1()
            .negate()

    override fun movements(query: SubledgerStatementQuery): SubledgerMovementPage {
        val pageSize = requireNotNull(query.pageSize) { "The statement reader sets a page size." }
        val account = accountOf(query.position) ?: return SubledgerMovementPage(emptyList(), null)
        val fetched =
            dsl
                .selectFrom(SHARE_MOVEMENT)
                .where(movementsOf(query.position, query.branchId))
                .and(SHARE_MOVEMENT.VALUE_DATE.between(query.fromDate, query.toDate))
                .and(query.cursor?.let { PLACE.gt(it.place()) } ?: DSL.noCondition())
                .orderBy(SHARE_MOVEMENT.VALUE_DATE, SHARE_MOVEMENT.ID)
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

    /**
     * Erasure overwrites a movement's reason, and so can make one that a page served look new. The
     * walk then restarts, which is the safe side.
     */
    override fun recordedBehindConsumedRange(
        position: SubledgerPosition,
        branchId: UUID?,
        cursor: SubledgerStatementCursor,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(SHARE_MOVEMENT)
                .where(movementsOf(position, branchId))
                .and(PLACE.le(cursor.place()))
                .and(SnapshotRowVisibility.notVisibleIn(cursor.recordedThrough)),
        )

    /** The account is a subquery, not a join, so that `xmin` is the movement's own. */
    private fun movementsOf(
        position: SubledgerPosition,
        branchId: UUID?,
    ): Condition =
        SHARE_MOVEMENT.ORGANISATION_ID
            .eq(position.organisationId)
            .and(
                SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(
                    dsl
                        .select(SHARE_ACCOUNT.ID)
                        .from(SHARE_ACCOUNT)
                        .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(position.organisationId))
                        .and(SHARE_ACCOUNT.ACCOUNT_NUMBER.eq(position.reference))
                        .and(branchId?.let(SHARE_ACCOUNT.BRANCH_ID::eq) ?: DSL.noCondition()),
                ),
            )

    private fun accountOf(position: SubledgerPosition): StatedAccount? =
        dsl
            .select(SHARE_ACCOUNT.BRANCH_ID, SHARE_PRODUCT.CURRENCY_CODE)
            .from(SHARE_ACCOUNT)
            .join(SHARE_PRODUCT)
            .on(SHARE_PRODUCT.ORGANISATION_ID.eq(SHARE_ACCOUNT.ORGANISATION_ID))
            .and(SHARE_PRODUCT.ID.eq(SHARE_ACCOUNT.SHARE_PRODUCT_ID))
            .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(position.organisationId))
            .and(SHARE_ACCOUNT.ACCOUNT_NUMBER.eq(position.reference))
            .fetchOne { StatedAccount(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    private fun SubledgerStatementCursor.place() = DSL.row(postingDate, movementId)

    private data class StatedAccount(
        val branchId: UUID,
        val currencyCode: String,
    )

    private companion object {
        val PLACE = DSL.row(SHARE_MOVEMENT.VALUE_DATE, SHARE_MOVEMENT.ID)
    }
}
