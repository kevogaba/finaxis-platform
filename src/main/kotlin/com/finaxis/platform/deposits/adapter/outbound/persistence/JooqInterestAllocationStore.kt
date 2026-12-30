package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.declaration.BranchJournal
import com.finaxis.platform.deposits.application.declaration.HeldDeposits
import com.finaxis.platform.deposits.application.declaration.InterestAllocationStore
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.NewInterestAllocation
import com.finaxis.platform.deposits.application.declaration.PostingBatch
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `rebate_allocation` (`V131`) up to its posting, and the balances it is worked out from. */
@Component
class JooqInterestAllocationStore(
    private val dsl: DSLContext,
) : InterestAllocationStore {
    override fun held(
        declaration: InterestDeclaration,
        dates: List<LocalDate>,
        after: UUID?,
        limit: Int,
    ): List<HeldDeposits> {
        val accounts =
            dsl
                .select(DEPOSIT_ACCOUNT.ID)
                .from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(declaration.organisationId))
                .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(declaration.product.id))
                .and(notClosed())
                .and(after?.let(DEPOSIT_ACCOUNT.ID::gt) ?: DSL.noCondition())
                .orderBy(DEPOSIT_ACCOUNT.ID)
                .limit(limit)
                .fetch { checkNotNull(it.value1()) }
        val sums = sums(declaration.organisationId, accounts, dates)
        return accounts.map { HeldDeposits(it, sums[it] ?: BigDecimal.ZERO) }
    }

    /** For each account, its balances on [dates] added up. */
    private fun sums(
        organisationId: UUID,
        accountIds: List<UUID>,
        dates: List<LocalDate>,
    ): Map<UUID, BigDecimal> {
        // A movement counts once for each asked day it had happened by.
        val days =
            dates
                .map<LocalDate, Field<Int>> {
                    DSL.`when`(DEPOSIT_MOVEMENT.VALUE_DATE.le(it), 1).otherwise(0)
                }.reduce { all, day -> all.plus(day) }
        return dsl
            .select(
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DSL.sum(DEPOSIT_MOVEMENT.AMOUNT.mul(days)),
            ).from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.`in`(accountIds))
            .and(DEPOSIT_MOVEMENT.VALUE_DATE.le(dates.last()))
            .and(standing())
            .groupBy(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID)
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
    }

    override fun openedAfter(
        organisationId: UUID,
        productId: UUID,
        date: LocalDate,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(DEPOSIT_MOVEMENT)
                .join(DEPOSIT_ACCOUNT)
                .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
                .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
                .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(productId))
                .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.eq(DepositMovementType.OPENING.name))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.gt(date))
                .and(standing()),
        )

    override fun insert(
        declaration: InterestDeclaration,
        shares: List<NewInterestAllocation>,
    ) {
        if (shares.isEmpty()) return
        val now = DSL.currentOffsetDateTime()
        val insert =
            dsl.insertInto(
                REBATE_ALLOCATION,
                REBATE_ALLOCATION.ORGANISATION_ID,
                REBATE_ALLOCATION.REBATE_DECLARATION_ID,
                REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID,
                REBATE_ALLOCATION.BASIS_AMOUNT,
                REBATE_ALLOCATION.GROSS,
                REBATE_ALLOCATION.CREATED_AT,
                REBATE_ALLOCATION.CREATED_BY,
                REBATE_ALLOCATION.UPDATED_AT,
                REBATE_ALLOCATION.UPDATED_BY,
            )
        val actorId = DSL.value(declaration.declaredBy)
        shares
            .fold(insert) { rows, share ->
                rows.values(
                    DSL.value(declaration.organisationId),
                    DSL.value(declaration.id),
                    DSL.value(share.accountId),
                    DSL.value(share.basisAmount),
                    DSL.value(share.gross),
                    now,
                    actorId,
                    now,
                    actorId,
                )
            }.execute()
    }

    override fun nextToPost(
        declaration: InterestDeclaration,
        limit: Int,
    ): PostingBatch? {
        val first = unposted(declaration, DSL.noCondition(), 1).singleOrNull() ?: return null
        val batch = unposted(declaration, DEPOSIT_ACCOUNT.BRANCH_ID.eq(first.branchId), limit)
        return PostingBatch(first.branchId, batch.map { it.id }, batch.sumOf { it.gross })
    }

    private data class Unposted(
        val id: UUID,
        val branchId: UUID,
        val gross: BigDecimal,
    )

    private fun unposted(
        declaration: InterestDeclaration,
        where: Condition,
        limit: Int,
    ): List<Unposted> =
        dsl
            .select(REBATE_ALLOCATION.ID, DEPOSIT_ACCOUNT.BRANCH_ID, REBATE_ALLOCATION.GROSS)
            .from(REBATE_ALLOCATION)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(REBATE_ALLOCATION.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.ID.eq(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID))
            .where(sharesOf(declaration))
            .and(REBATE_ALLOCATION.POSTING_JOURNAL_ID.isNull)
            .and(REBATE_ALLOCATION.GROSS.gt(DSL.inline(BigDecimal.ZERO)))
            .and(where)
            .orderBy(REBATE_ALLOCATION.ID)
            .limit(limit)
            .fetch {
                Unposted(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                )
            }

    override fun posted(
        declaration: InterestDeclaration,
        batch: PostingBatch,
        journalEntryId: UUID,
        on: LocalDate,
    ) {
        val posted =
            dsl
                .update(REBATE_ALLOCATION)
                .set(REBATE_ALLOCATION.POSTING_JOURNAL_ID, journalEntryId)
                .set(REBATE_ALLOCATION.POSTED_ON, on)
                .set(REBATE_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_ALLOCATION.UPDATED_BY, checkNotNull(declaration.decision).by)
                .set(REBATE_ALLOCATION.ROW_VERSION, REBATE_ALLOCATION.ROW_VERSION.plus(1))
                .where(sharesOf(declaration))
                .and(REBATE_ALLOCATION.ID.`in`(batch.allocationIds))
                .and(REBATE_ALLOCATION.POSTING_JOURNAL_ID.isNull)
                .execute()
        check(posted == batch.allocationIds.size) { "A share of the batch was posted already." }
    }

    override fun journals(declaration: InterestDeclaration): List<BranchJournal> =
        dsl
            .selectDistinct(DEPOSIT_ACCOUNT.BRANCH_ID, REBATE_ALLOCATION.POSTING_JOURNAL_ID)
            .from(REBATE_ALLOCATION)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(REBATE_ALLOCATION.ORGANISATION_ID))
            .and(DEPOSIT_ACCOUNT.ID.eq(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID))
            .where(sharesOf(declaration))
            .and(REBATE_ALLOCATION.POSTING_JOURNAL_ID.isNotNull)
            .orderBy(REBATE_ALLOCATION.POSTING_JOURNAL_ID)
            .fetch { BranchJournal(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    override fun anyPaid(declaration: InterestDeclaration): Boolean =
        dsl.fetchExists(
            REBATE_ALLOCATION,
            sharesOf(declaration).and(REBATE_ALLOCATION.NET.isNotNull),
        )
}

/** A movement that is no reversal and was not reversed. */
internal fun standing(): Condition {
    val reversal = DEPOSIT_MOVEMENT.`as`("reversal")
    return DEPOSIT_MOVEMENT.REVERSES_MOVEMENT_ID.isNull.andNotExists(
        DSL
            .selectOne()
            .from(reversal)
            .where(reversal.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(reversal.REVERSES_MOVEMENT_ID.eq(DEPOSIT_MOVEMENT.ID)),
    )
}
