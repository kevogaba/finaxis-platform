package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.charge.ChargeRun
import com.finaxis.platform.deposits.application.charge.ChargeableAccount
import com.finaxis.platform.deposits.application.charge.DepositChargeStore
import com.finaxis.platform.deposits.application.charge.MonthCharge
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CHARGE_RUN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The month-end charges in `deposit_movement`, `deposit_balance` and `deposit_charge_run`. */
@Component
class JooqDepositChargeStore(
    private val dsl: DSLContext,
) : DepositChargeStore {
    override fun hold(charge: MonthCharge): ChargeRun? {
        val now = DSL.currentOffsetDateTime()
        val scope = charge.scope
        dsl
            .insertInto(DEPOSIT_CHARGE_RUN)
            .set(DEPOSIT_CHARGE_RUN.ORGANISATION_ID, scope.organisationId)
            .set(DEPOSIT_CHARGE_RUN.DEPOSIT_PRODUCT_ID, scope.productId)
            .set(DEPOSIT_CHARGE_RUN.BRANCH_ID, scope.branchId)
            .set(DEPOSIT_CHARGE_RUN.KIND, charge.kind.name)
            .set(DEPOSIT_CHARGE_RUN.CHARGE_MONTH, charge.month.atDay(1))
            .set(DEPOSIT_CHARGE_RUN.STATUS, RUNNING)
            .set(DEPOSIT_CHARGE_RUN.CREATED_AT, now)
            .set(DEPOSIT_CHARGE_RUN.CREATED_BY, SystemActor.ID)
            .set(DEPOSIT_CHARGE_RUN.UPDATED_AT, now)
            .set(DEPOSIT_CHARGE_RUN.UPDATED_BY, SystemActor.ID)
            .onConflictDoNothing()
            .execute()
        return dsl
            .selectFrom(DEPOSIT_CHARGE_RUN)
            .where(DEPOSIT_CHARGE_RUN.ORGANISATION_ID.eq(scope.organisationId))
            .and(DEPOSIT_CHARGE_RUN.DEPOSIT_PRODUCT_ID.eq(scope.productId))
            .and(DEPOSIT_CHARGE_RUN.BRANCH_ID.eq(scope.branchId))
            .and(DEPOSIT_CHARGE_RUN.KIND.eq(charge.kind.name))
            .and(DEPOSIT_CHARGE_RUN.CHARGE_MONTH.eq(charge.month.atDay(1)))
            .forUpdate()
            .fetchSingle()
            .takeIf { it.status == RUNNING }
            ?.let {
                ChargeRun(
                    id = checkNotNull(it.id),
                    charge = charge,
                    lastAccountId = it.lastAccountId,
                    accounts = checkNotNull(it.accounts),
                )
            }
    }

    override fun advance(run: ChargeRun) =
        change(
            run,
            mapOf(
                DEPOSIT_CHARGE_RUN.LAST_ACCOUNT_ID to run.lastAccountId,
                DEPOSIT_CHARGE_RUN.ACCOUNTS to run.accounts,
            ),
        )

    override fun finish(run: ChargeRun) = change(run, mapOf(DEPOSIT_CHARGE_RUN.STATUS to DONE))

    private fun change(
        run: ChargeRun,
        values: Map<out Field<*>, Any?>,
    ) {
        dsl
            .update(DEPOSIT_CHARGE_RUN)
            .set(values)
            .set(DEPOSIT_CHARGE_RUN.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(DEPOSIT_CHARGE_RUN.UPDATED_BY, SystemActor.ID)
            .set(DEPOSIT_CHARGE_RUN.ROW_VERSION, DEPOSIT_CHARGE_RUN.ROW_VERSION.plus(1))
            .where(DEPOSIT_CHARGE_RUN.ORGANISATION_ID.eq(run.charge.scope.organisationId))
            .and(DEPOSIT_CHARGE_RUN.ID.eq(run.id))
            .execute()
    }

    override fun next(
        run: ChargeRun,
        limit: Int,
    ): List<ChargeableAccount> {
        val charge = run.charge
        val scope = charge.scope
        val held =
            dsl
                .select(DEPOSIT_ACCOUNT.ID)
                .from(DEPOSIT_ACCOUNT)
                .join(DEPOSIT_BALANCE)
                .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(scope.organisationId))
                .and(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID.eq(scope.productId))
                .and(DEPOSIT_ACCOUNT.BRANCH_ID.eq(scope.branchId))
                .and(DEPOSIT_ACCOUNT.STATUS.`in`(IN_USE))
                .and(DEPOSIT_ACCOUNT.OPENED_ON.le(charge.month.atDay(1)))
                .and(run.lastAccountId?.let(DEPOSIT_ACCOUNT.ID::gt) ?: DSL.noCondition())
                .and(DSL.not(unclaimedCaseOpen()))
                .orderBy(DEPOSIT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .of(DEPOSIT_BALANCE)
                .fetch { checkNotNull(it.value1()) }
        if (held.isEmpty()) return emptyList()
        // Read once they are held: a statement that waited read the movements as they were before.
        val since =
            dsl
                .select(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, DSL.sum(DEPOSIT_MOVEMENT.AMOUNT))
                .from(DEPOSIT_MOVEMENT)
                .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(scope.organisationId))
                .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.`in`(held))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.gt(charge.month.atEndOfMonth()))
                .groupBy(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID)
                .fetch()
                .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
        return dsl
            .selectDepositAccounts(scope.organisationId, DEPOSIT_ACCOUNT.ID.`in`(held))
            .orderBy(DEPOSIT_ACCOUNT.ID)
            .fetch { it.toDepositAccount() }
            .map {
                ChargeableAccount(
                    accountId = it.id,
                    available = it.available,
                    heldAtMonthEnd = it.ledgerBalance - (since[it.id] ?: BigDecimal.ZERO),
                )
            }
    }

    override fun take(
        charge: MonthCharge,
        amounts: Map<UUID, BigDecimal>,
        journalEntryId: UUID,
        on: LocalDate,
    ) {
        val now = DSL.currentOffsetDateTime()
        val scope = charge.scope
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
            ).valuesOfRows(
                amounts.map { (accountId, amount) ->
                    DSL.row(
                        DSL.value(scope.organisationId),
                        DSL.value(accountId),
                        DSL.value(scope.family.name),
                        DSL.value(DepositMovementType.CHARGE.name),
                        DSL.value(amount.negate()),
                        DSL.value(on),
                        DSL.value(charge.reference()),
                        DSL.value(journalEntryId),
                        now,
                        DSL.value(SystemActor.ID),
                    )
                },
            ).execute()
        dsl.addMovementsOf(scope.organisationId, journalEntryId, SystemActor.ID)
    }

    private fun MonthCharge.reference(): String = DepositReferences.monthCharge(kind, month)

    private companion object {
        const val RUNNING = "RUNNING"
        const val DONE = "DONE"
        val IN_USE = listOf(DepositAccountStatus.OPEN.name, DepositAccountStatus.DORMANT.name)
    }
}
