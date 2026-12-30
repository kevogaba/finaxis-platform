package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestPaymentStore
import com.finaxis.platform.deposits.application.declaration.InterestSplit
import com.finaxis.platform.deposits.application.declaration.OwedInterest
import com.finaxis.platform.deposits.application.declaration.PaidWith
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.REBATE_ALLOCATION
import com.finaxis.platform.jooq.tables.references.REBATE_PAYMENT_RETURN
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.DataType
import org.jooq.Record
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** The payment of `rebate_allocation` and its returns (`V131`), many shares in a statement. */
@Component
class JooqInterestPaymentStore(
    private val dsl: DSLContext,
) : InterestPaymentStore {
    override fun routes(
        declaration: InterestDeclaration,
        default: InterestRoute,
    ): Set<InterestRoute> =
        dsl
            .selectDistinct(DEPOSIT_ACCOUNT.INTEREST_ROUTE)
            .from(REBATE_ALLOCATION)
            .join(DEPOSIT_ACCOUNT)
            .on(accountOfShare())
            .where(sharesOf(declaration))
            .and(stillOwed())
            .fetch { it.value1()?.let(InterestRoute::valueOf) ?: default }
            .toSet()

    override fun owed(
        declaration: InterestDeclaration,
        route: InterestRoute,
        default: InterestRoute,
        after: UUID?,
        limit: Int,
    ): List<OwedInterest> {
        val chosen = DEPOSIT_ACCOUNT.INTEREST_ROUTE.eq(route.name)
        return shares(
            declaration,
            (if (route == default) chosen.or(DEPOSIT_ACCOUNT.INTEREST_ROUTE.isNull) else chosen)
                .and(after?.let(REBATE_ALLOCATION.ID::gt) ?: DSL.noCondition()),
        ).orderBy(REBATE_ALLOCATION.ID)
            .limit(limit)
            .fetch { it.toOwed() }
    }

    override fun lockOwed(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        intoDeposits: Boolean,
    ): List<OwedInterest> {
        if (allocationIds.isEmpty()) return emptyList()
        val wanted = REBATE_ALLOCATION.ID.`in`(allocationIds)
        val locked =
            if (intoDeposits) {
                shares(declaration, wanted.and(notClosed()))
                    .orderBy(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID)
                    .forUpdate()
                    .of(REBATE_ALLOCATION, DEPOSIT_ACCOUNT, DEPOSIT_BALANCE)
            } else {
                shares(declaration, wanted)
                    .orderBy(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID)
                    .forUpdate()
                    .of(REBATE_ALLOCATION, DEPOSIT_ACCOUNT)
            }
        return locked.fetch { it.toOwed() }
    }

    @Suppress("SpreadOperator") // jOOQ takes the rows of a VALUES table one by one.
    override fun taxed(
        declaration: InterestDeclaration,
        splits: Map<UUID, InterestSplit>,
        withheld: PaidWith?,
    ) {
        val given =
            DSL
                .values(
                    *splits
                        .map { (id, split) ->
                            DSL.row(
                                DSL.cast(id, SQLDataType.UUID),
                                DSL.cast(split.withholdingTax, AMOUNT),
                                DSL.cast(split.net, AMOUNT),
                            )
                        }.toTypedArray(),
                ).`as`("given", SHARE.name, TAX.name, NET.name)
        // A share too small to be taxed names no journal of the tax.
        val taxed = checkNotNull(given.field(TAX)).gt(DSL.inline(BigDecimal.ZERO))
        val updated =
            dsl
                .update(REBATE_ALLOCATION)
                .set(REBATE_ALLOCATION.WITHHOLDING_TAX, given.field(TAX))
                .set(REBATE_ALLOCATION.NET, given.field(NET))
                .set(
                    REBATE_ALLOCATION.TAX_JOURNAL_ID,
                    DSL.`when`(taxed, DSL.cast(withheld?.journalEntryId, SQLDataType.UUID)),
                ).set(
                    REBATE_ALLOCATION.TAXED_ON,
                    DSL.`when`(taxed, DSL.cast(withheld?.on, SQLDataType.LOCALDATE)),
                ).set(REBATE_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_ALLOCATION.ROW_VERSION, REBATE_ALLOCATION.ROW_VERSION.plus(1))
                .from(given)
                .where(sharesOf(declaration))
                .and(REBATE_ALLOCATION.ID.eq(given.field(SHARE)))
                .and(REBATE_ALLOCATION.NET.isNull)
                .execute()
        check(updated == splits.size) { "A share was taxed already." }
    }

    override fun paid(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        route: InterestRoute,
        payment: PaidWith,
    ) {
        val updated =
            dsl
                .update(REBATE_ALLOCATION)
                .set(REBATE_ALLOCATION.PAYMENT_JOURNAL_ID, payment.journalEntryId)
                .set(REBATE_ALLOCATION.PAID_ON, payment.on)
                .set(REBATE_ALLOCATION.PAID_ROUTE, route.name)
                .set(REBATE_ALLOCATION.PAYMENT_ATTEMPT, REBATE_ALLOCATION.PAYMENT_ATTEMPT.plus(1))
                .set(REBATE_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_ALLOCATION.UPDATED_BY, payment.actorId)
                .set(REBATE_ALLOCATION.ROW_VERSION, REBATE_ALLOCATION.ROW_VERSION.plus(1))
                .where(sharesOf(declaration))
                .and(REBATE_ALLOCATION.ID.`in`(allocationIds))
                .and(REBATE_ALLOCATION.PAID_ON.isNull)
                .execute()
        check(updated == allocationIds.size) { "A share was paid already." }
    }

    override fun credit(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        payment: PaidWith,
    ) {
        dsl
            .insertInto(
                DEPOSIT_MOVEMENT,
                DEPOSIT_MOVEMENT.ORGANISATION_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_FAMILY,
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                DEPOSIT_MOVEMENT.AMOUNT,
                DEPOSIT_MOVEMENT.VALUE_DATE,
                DEPOSIT_MOVEMENT.SOURCE_REFERENCE,
                DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID,
                DEPOSIT_MOVEMENT.CREATED_AT,
                DEPOSIT_MOVEMENT.CREATED_BY,
            ).select(
                dsl
                    .select(
                        REBATE_ALLOCATION.ORGANISATION_ID,
                        REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID,
                        DSL.`val`(declaration.product.family.name),
                        DSL.`val`(DepositMovementType.INTEREST.name),
                        REBATE_ALLOCATION.NET,
                        DSL.`val`(payment.on),
                        DSL.`val`(DepositReferences.declared(declaration.id)),
                        DSL.`val`(payment.journalEntryId),
                        DSL.currentOffsetDateTime(),
                        DSL.`val`(payment.actorId),
                    ).from(REBATE_ALLOCATION)
                    .where(sharesOf(declaration))
                    .and(REBATE_ALLOCATION.ID.`in`(allocationIds)),
            ).execute()
        dsl
            .update(DEPOSIT_BALANCE)
            .set(
                DEPOSIT_BALANCE.LEDGER_BALANCE,
                DEPOSIT_BALANCE.LEDGER_BALANCE.plus(DEPOSIT_MOVEMENT.AMOUNT),
            ).set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, DEPOSIT_MOVEMENT.ID)
            .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_BALANCE.UPDATED_BY, payment.actorId)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(declaration.organisationId))
            .and(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID.eq(payment.journalEntryId))
            .and(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
            .execute()
    }

    override fun declarationOf(
        organisationId: UUID,
        allocationId: UUID,
    ): UUID =
        checkNotNull(
            dsl
                .select(REBATE_ALLOCATION.REBATE_DECLARATION_ID)
                .from(REBATE_ALLOCATION)
                .where(REBATE_ALLOCATION.ORGANISATION_ID.eq(organisationId))
                .and(REBATE_ALLOCATION.ID.eq(allocationId))
                .fetchSingle()
                .value1(),
        )

    override fun returned(
        declaration: InterestDeclaration,
        allocationId: UUID,
        reversal: PaidWith,
    ) {
        val kept = keepReturn(declaration, allocationId, reversal)
        check(kept == 1) { "The share was not paid out." }
        val updated =
            dsl
                .update(REBATE_ALLOCATION)
                .setNull(REBATE_ALLOCATION.PAYMENT_JOURNAL_ID)
                .setNull(REBATE_ALLOCATION.PAID_ON)
                .setNull(REBATE_ALLOCATION.PAID_ROUTE)
                .set(REBATE_ALLOCATION.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(REBATE_ALLOCATION.UPDATED_BY, reversal.actorId)
                .set(REBATE_ALLOCATION.ROW_VERSION, REBATE_ALLOCATION.ROW_VERSION.plus(1))
                .where(sharesOf(declaration))
                .and(REBATE_ALLOCATION.ID.eq(allocationId))
                .execute()
        check(updated == 1) { "The share was not found." }
    }

    /** Keeps from when until when the share was paid, before its payment is cleared. */
    private fun keepReturn(
        declaration: InterestDeclaration,
        allocationId: UUID,
        reversal: PaidWith,
    ): Int {
        val now = DSL.currentOffsetDateTime()
        return dsl
            .insertInto(
                REBATE_PAYMENT_RETURN,
                REBATE_PAYMENT_RETURN.ORGANISATION_ID,
                REBATE_PAYMENT_RETURN.REBATE_ALLOCATION_ID,
                REBATE_PAYMENT_RETURN.PAYMENT_JOURNAL_ID,
                REBATE_PAYMENT_RETURN.PAID_ON,
                REBATE_PAYMENT_RETURN.REVERSAL_JOURNAL_ID,
                REBATE_PAYMENT_RETURN.RETURNED_ON,
                REBATE_PAYMENT_RETURN.CREATED_AT,
                REBATE_PAYMENT_RETURN.CREATED_BY,
                REBATE_PAYMENT_RETURN.UPDATED_AT,
            ).select(
                dsl
                    .select(
                        REBATE_ALLOCATION.ORGANISATION_ID,
                        REBATE_ALLOCATION.ID,
                        REBATE_ALLOCATION.PAYMENT_JOURNAL_ID,
                        REBATE_ALLOCATION.PAID_ON,
                        DSL.`val`(reversal.journalEntryId),
                        DSL.`val`(reversal.on),
                        now,
                        DSL.`val`(reversal.actorId),
                        now,
                    ).from(REBATE_ALLOCATION)
                    .where(sharesOf(declaration))
                    .and(REBATE_ALLOCATION.ID.eq(allocationId))
                    .and(REBATE_ALLOCATION.PAID_ROUTE.eq(InterestRoute.CASH.name)),
            ).execute()
    }

    private fun shares(
        declaration: InterestDeclaration,
        wanted: Condition,
    ) = dsl
        .select(
            REBATE_ALLOCATION.ID,
            REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID,
            REBATE_ALLOCATION.GROSS,
            REBATE_ALLOCATION.WITHHOLDING_TAX,
            REBATE_ALLOCATION.NET,
            REBATE_ALLOCATION.PAYMENT_ATTEMPT,
            DEPOSIT_ACCOUNT.MEMBER_ID,
            DEPOSIT_ACCOUNT.BRANCH_ID,
            DEPOSIT_ACCOUNT.INTEREST_ROUTE,
        ).from(REBATE_ALLOCATION)
        .join(DEPOSIT_ACCOUNT)
        .on(accountOfShare())
        .join(DEPOSIT_BALANCE)
        .on(balanceOfAccount())
        .where(sharesOf(declaration))
        .and(stillOwed())
        .and(wanted)

    private fun Record.toOwed() =
        OwedInterest(
            allocationId = checkNotNull(get(REBATE_ALLOCATION.ID)),
            accountId = checkNotNull(get(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID)),
            memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
            branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
            gross = checkNotNull(get(REBATE_ALLOCATION.GROSS)),
            split = interestSplit(),
            attempt = checkNotNull(get(REBATE_ALLOCATION.PAYMENT_ATTEMPT)),
            route = get(DEPOSIT_ACCOUNT.INTEREST_ROUTE)?.let(InterestRoute::valueOf),
        )

    private fun accountOfShare(): Condition =
        DEPOSIT_ACCOUNT.ORGANISATION_ID
            .eq(REBATE_ALLOCATION.ORGANISATION_ID)
            .and(DEPOSIT_ACCOUNT.ID.eq(REBATE_ALLOCATION.DEPOSIT_ACCOUNT_ID))

    private companion object {
        val AMOUNT: DataType<BigDecimal> = SQLDataType.NUMERIC(23, 6)
        val SHARE = DSL.field(DSL.name("share_id"), SQLDataType.UUID)
        val TAX = DSL.field(DSL.name("tax"), AMOUNT)
        val NET = DSL.field(DSL.name("net"), AMOUNT)
    }
}
