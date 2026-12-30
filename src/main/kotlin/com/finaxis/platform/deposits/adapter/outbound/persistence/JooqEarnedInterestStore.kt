package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.interest.AccruedBatch
import com.finaxis.platform.deposits.application.interest.EarnedInterestStore
import com.finaxis.platform.deposits.application.interest.EarningAccount
import com.finaxis.platform.deposits.application.interest.InterestPayout
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.interest.InterestScope
import com.finaxis.platform.deposits.application.interest.InterestShare
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.EarningAmount
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.DataType
import org.jooq.Record3
import org.jooq.Record4
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What accounts earn, kept beside their balance (`V127`). A batch is read in two steps, the
 * accounts with their locks and then their movements, so that no movement is missed that was
 * committed while the locks were waited for.
 */
@Component
class JooqEarnedInterestStore(
    private val dsl: DSLContext,
) : EarnedInterestStore {
    override fun nextToAccrue(
        run: InterestRun,
        limit: Int,
    ): List<EarningAccount> {
        val nextDay = nextDayOfAccount()
        val held =
            dsl
                .select(
                    DEPOSIT_ACCOUNT.ID,
                    nextDay,
                    DEPOSIT_BALANCE.LEDGER_BALANCE,
                    DEPOSIT_BALANCE.ACCRUED_INTEREST,
                ).from(DEPOSIT_ACCOUNT)
                .join(DEPOSIT_BALANCE)
                .on(balanceOfAccount())
                .where(accountsOf(run.scope))
                .and(notClosed())
                .and(nextDay.le(run.accruedOn))
                .and(run.lastAccountId?.let(DEPOSIT_ACCOUNT.ID::gt) ?: DSL.noCondition())
                .orderBy(DEPOSIT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .of(DEPOSIT_BALANCE)
                .fetch()
        if (held.isEmpty()) return emptyList()
        val nextDays =
            held.associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
        if (run.scope.productType in TERM_TYPES) {
            val terms = dsl.earningTerms(run.scope.organisationId, nextDays)
            return held.map {
                val id = checkNotNull(it.value1())
                EarningAccount(
                    accountId = id,
                    nextDay = nextDays.getValue(id),
                    balance = checkNotNull(it.value3()),
                    accrued = checkNotNull(it.value4()),
                    movements = emptyList(),
                    undoneOn = emptySet(),
                    history = emptyList(),
                    terms = terms[id].orEmpty(),
                )
            }
        }
        return earningByBalance(run.scope, held, nextDays)
    }

    private fun earningByBalance(
        scope: InterestScope,
        held: List<Record4<UUID?, LocalDate?, BigDecimal?, BigDecimal?>>,
        nextDays: Map<UUID, LocalDate>,
    ): List<EarningAccount> {
        val moved = movements(scope, nextDays.keys, nextDays.values.min())
        val undone =
            moved.mapValues { (account, all) ->
                val from = nextDays.getValue(account)
                all
                    .filter { it.undoes != null && it.earnsFrom >= from }
                    .filter { it.earnsFrom > checkNotNull(it.undoes) }
                    .map { it.earnsFrom }
                    .toSet()
            }
        val histories = histories(scope, undone.filterValues { it.isNotEmpty() }.keys)
        return held.map {
            val id = checkNotNull(it.value1())
            val from = nextDays.getValue(id)
            EarningAccount(
                accountId = id,
                nextDay = from,
                balance = checkNotNull(it.value3()),
                accrued = checkNotNull(it.value4()),
                movements =
                    moved[id]
                        .orEmpty()
                        .filter { movement -> movement.earnsFrom > from }
                        .map { movement -> EarningAmount(movement.amount, movement.earnsFrom) },
                undoneOn = undone[id].orEmpty(),
                history = histories[id].orEmpty(),
            )
        }
    }

    override fun accrue(
        run: InterestRun,
        batch: AccruedBatch,
    ) {
        val now = values(batch.accrued.map { (id, accrued) -> Triple(id, accrued, null) })
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.ACCRUED_INTEREST, now.field(FIRST_AMOUNT))
            .set(DEPOSIT_BALANCE.ACCRUED_TO, run.accruedOn)
            .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_BALANCE.UPDATED_BY, SystemActor.ID)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .from(now)
            .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(run.scope.organisationId))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(now.field(ACCOUNT)))
            .execute()
    }

    override fun nextToPay(
        scope: InterestScope,
        after: UUID?,
        atLeast: BigDecimal,
        limit: Int,
    ): Map<UUID, BigDecimal> =
        dsl
            .select(DEPOSIT_ACCOUNT.ID, DEPOSIT_BALANCE.ACCRUED_INTEREST)
            .from(DEPOSIT_ACCOUNT)
            .join(DEPOSIT_BALANCE)
            .on(balanceOfAccount())
            .where(owed(scope, atLeast))
            .and(after?.let(DEPOSIT_ACCOUNT.ID::gt) ?: DSL.noCondition())
            .orderBy(DEPOSIT_ACCOUNT.ID)
            .limit(limit)
            .forUpdate()
            .of(DEPOSIT_BALANCE)
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }

    override fun anyOwed(
        scope: InterestScope,
        amount: BigDecimal,
    ): Boolean =
        dsl.fetchExists(
            dsl
                .selectOne()
                .from(DEPOSIT_ACCOUNT)
                .join(DEPOSIT_BALANCE)
                .on(balanceOfAccount())
                .where(owed(scope, amount)),
        )

    override fun pay(
        paid: InterestPayout,
        shares: List<InterestShare>,
        journalEntryId: UUID,
    ) {
        val run = paid.run
        val given = values(shares.map { Triple(it.accountId, it.net, it.gross) })
        dsl
            .insertInto(
                DEPOSIT_MOVEMENT,
                DEPOSIT_MOVEMENT.ORGANISATION_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_MOVEMENT.DEPOSIT_FAMILY,
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                DEPOSIT_MOVEMENT.AMOUNT,
                DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE,
                DEPOSIT_MOVEMENT.VALUE_DATE,
                DEPOSIT_MOVEMENT.SOURCE_REFERENCE,
                DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID,
                DEPOSIT_MOVEMENT.CREATED_AT,
                DEPOSIT_MOVEMENT.CREATED_BY,
            ).select(
                dsl
                    .select(
                        DSL.`val`(run.scope.organisationId),
                        given.field(ACCOUNT),
                        DSL.`val`(run.scope.family.name),
                        DSL.`val`(DepositMovementType.INTEREST.name),
                        given.field(FIRST_AMOUNT),
                        given.field(SECOND_AMOUNT)?.neg(),
                        DSL.`val`(paid.on),
                        DSL.`val`(DepositReferences.interest(run.id)),
                        DSL.`val`(journalEntryId),
                        DSL.currentOffsetDateTime(),
                        DSL.`val`(paid.actorId),
                    ).from(given),
            ).execute()
        dsl
            .update(DEPOSIT_BALANCE)
            .set(
                DEPOSIT_BALANCE.LEDGER_BALANCE,
                DEPOSIT_BALANCE.LEDGER_BALANCE.plus(DEPOSIT_MOVEMENT.AMOUNT),
            ).set(
                DEPOSIT_BALANCE.ACCRUED_INTEREST,
                DEPOSIT_BALANCE.ACCRUED_INTEREST.plus(DEPOSIT_MOVEMENT.ACCRUED_INTEREST_CHANGE),
            ).set(DEPOSIT_BALANCE.LAST_MOVEMENT_ID, DEPOSIT_MOVEMENT.ID)
            .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_BALANCE.UPDATED_BY, paid.actorId)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(run.scope.organisationId))
            .and(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID.eq(journalEntryId))
            .and(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
            .execute()
    }

    override fun forfeit(
        organisationId: UUID,
        accountId: UUID,
        amount: BigDecimal,
        actorId: UUID,
    ) {
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.ACCRUED_INTEREST, DEPOSIT_BALANCE.ACCRUED_INTEREST.minus(amount))
            .set(DEPOSIT_BALANCE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_BALANCE.UPDATED_BY, actorId)
            .set(DEPOSIT_BALANCE.ROW_VERSION, DEPOSIT_BALANCE.ROW_VERSION.plus(1))
            .where(DEPOSIT_BALANCE.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(accountId))
            .execute()
    }

    override fun paidWith(run: InterestRun): Int =
        dsl.fetchCount(
            DEPOSIT_MOVEMENT,
            DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(run.scope.organisationId),
            DEPOSIT_MOVEMENT.SOURCE_REFERENCE.eq(DepositReferences.interest(run.id)),
            // An account that closed later was paid with the same run, on its own day.
            DEPOSIT_MOVEMENT.VALUE_DATE.eq(run.accruedOn),
        )

    /** A movement, from when it earns; [undoes] is from when what it undid did, if anything. */
    private data class Moved(
        val accountId: UUID,
        val amount: BigDecimal,
        val earnsFrom: LocalDate,
        val undoes: LocalDate?,
    )

    /** The movements of [accounts] dated on [from] or later, by account. */
    private fun movements(
        scope: InterestScope,
        accounts: Set<UUID>,
        from: LocalDate,
    ): Map<UUID, List<Moved>> {
        val original = DEPOSIT_MOVEMENT.`as`("original")
        return dsl
            .select(
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_MOVEMENT.AMOUNT,
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                DEPOSIT_MOVEMENT.VALUE_DATE,
                original.MOVEMENT_TYPE,
                original.VALUE_DATE,
            ).from(DEPOSIT_MOVEMENT)
            .leftJoin(original)
            .on(original.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(original.ID.eq(DEPOSIT_MOVEMENT.REVERSES_MOVEMENT_ID))
            .where(movementsOf(scope, accounts))
            .and(DEPOSIT_MOVEMENT.VALUE_DATE.ge(from))
            .fetch {
                Moved(
                    accountId = checkNotNull(it.value1()),
                    amount = checkNotNull(it.value2()),
                    earnsFrom = earnsFrom(checkNotNull(it.value3()), checkNotNull(it.value4())),
                    undoes = it.value6()?.let { on -> earnsFrom(checkNotNull(it.value5()), on) },
                )
            }.groupBy { it.accountId }
    }

    /** All that [accounts] ever held, each amount with the day it was undone, by account. */
    private fun histories(
        scope: InterestScope,
        accounts: Set<UUID>,
    ): Map<UUID, List<EarningAmount>> {
        if (accounts.isEmpty()) return emptyMap()
        val undoing = DEPOSIT_MOVEMENT.`as`("undoing")
        return dsl
            .select(
                DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID,
                DEPOSIT_MOVEMENT.AMOUNT,
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                DEPOSIT_MOVEMENT.VALUE_DATE,
                undoing.VALUE_DATE,
            ).from(DEPOSIT_MOVEMENT)
            .leftJoin(undoing)
            .on(undoing.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
            .and(undoing.REVERSES_MOVEMENT_ID.eq(DEPOSIT_MOVEMENT.ID))
            .where(movementsOf(scope, accounts))
            .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.ne(DepositMovementType.REVERSAL.name))
            .fetch {
                checkNotNull(it.value1()) to
                    EarningAmount(
                        amount = checkNotNull(it.value2()),
                        earnsFrom =
                            earnsFrom(checkNotNull(it.value3()), checkNotNull(it.value4())),
                        undoneOn = it.value5(),
                    )
            }.groupBy({ it.first }, { it.second })
    }

    /** Interest, and what an opening brought in, was held when its day ended. */
    private fun earnsFrom(
        type: String,
        valueDate: LocalDate,
    ): LocalDate =
        if (DepositMovementType.valueOf(type) in EARNS_NEXT_DAY) {
            valueDate.plusDays(1)
        } else {
            valueDate
        }

    private fun movementsOf(
        scope: InterestScope,
        accounts: Set<UUID>,
    ): Condition =
        DEPOSIT_MOVEMENT.ORGANISATION_ID
            .eq(scope.organisationId)
            .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.`in`(accounts))

    private fun owed(
        scope: InterestScope,
        atLeast: BigDecimal,
    ): Condition =
        accountsOf(scope)
            .and(notClosed())
            .and(DEPOSIT_BALANCE.ACCRUED_INTEREST.ge(atLeast))

    /** One row for each account with its one or two amounts, typed for PostgreSQL. */
    @Suppress("SpreadOperator") // jOOQ takes the rows of a VALUES table one by one.
    private fun values(
        rows: List<Triple<UUID, BigDecimal, BigDecimal?>>,
    ): Table<Record3<UUID, BigDecimal, BigDecimal>> =
        DSL
            .values(
                *rows
                    .map { (id, first, second) ->
                        DSL.row(
                            DSL.cast(id, SQLDataType.UUID),
                            DSL.cast(first, AMOUNT),
                            DSL.cast(second, AMOUNT),
                        )
                    }.toTypedArray(),
            ).`as`("given", ACCOUNT.name, FIRST_AMOUNT.name, SECOND_AMOUNT.name)

    private companion object {
        val EARNS_NEXT_DAY = setOf(DepositMovementType.INTEREST, DepositMovementType.OPENING)
        val AMOUNT: DataType<BigDecimal> = SQLDataType.NUMERIC(23, 6)
        val ACCOUNT = DSL.field(DSL.name("account_id"), SQLDataType.UUID)
        val FIRST_AMOUNT = DSL.field(DSL.name("first_amount"), AMOUNT)
        val SECOND_AMOUNT = DSL.field(DSL.name("second_amount"), AMOUNT)
    }
}
