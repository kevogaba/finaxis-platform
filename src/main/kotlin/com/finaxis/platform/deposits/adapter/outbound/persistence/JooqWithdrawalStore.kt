package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.SavingsWithdrawal
import com.finaxis.platform.deposits.application.account.WithdrawalFilter
import com.finaxis.platform.deposits.application.account.WithdrawalNotice
import com.finaxis.platform.deposits.application.account.WithdrawalPayment
import com.finaxis.platform.deposits.application.account.WithdrawalStore
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.SAVINGS_WITHDRAWAL
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Record
import org.jooq.SelectConditionStep
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** `savings_withdrawal` (`V132`); tenant-scoped throughout. */
@Component
class JooqWithdrawalStore(
    private val dsl: DSLContext,
) : WithdrawalStore {
    override fun announce(
        account: DepositAccount,
        amount: BigDecimal,
        notice: WithdrawalNotice,
        actorId: UUID,
    ): SavingsWithdrawal =
        insert(
            account,
            actorId,
            mapOf(
                SAVINGS_WITHDRAWAL.AMOUNT to amount,
                SAVINGS_WITHDRAWAL.STATUS to WithdrawalStatus.NOTICE.name,
                SAVINGS_WITHDRAWAL.NOTICE_GIVEN_ON to notice.givenOn,
                SAVINGS_WITHDRAWAL.AVAILABLE_ON to notice.availableOn,
            ),
        )

    override fun record(
        account: DepositAccount,
        id: UUID,
        amount: BigDecimal,
        payment: WithdrawalPayment,
        actorId: UUID,
    ): SavingsWithdrawal =
        insert(
            account,
            actorId,
            mapOf(SAVINGS_WITHDRAWAL.ID to id, SAVINGS_WITHDRAWAL.AMOUNT to amount) +
                paid(payment),
        )

    override fun markPosted(
        withdrawal: SavingsWithdrawal,
        payment: WithdrawalPayment,
        actorId: UUID,
    ): SavingsWithdrawal = change(withdrawal, actorId, paid(payment))

    override fun cancel(
        withdrawal: SavingsWithdrawal,
        actorId: UUID,
    ): SavingsWithdrawal =
        change(
            withdrawal,
            actorId,
            mapOf(SAVINGS_WITHDRAWAL.STATUS to WithdrawalStatus.CANCELLED.name),
        )

    override fun markReturned(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    ) = write(
        organisationId,
        id,
        actorId,
        WithdrawalStatus.POSTED,
        mapOf(SAVINGS_WITHDRAWAL.STATUS to WithdrawalStatus.RETURNED.name),
    )

    override fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean,
    ): SavingsWithdrawal? {
        val select = select(scope, SAVINGS_WITHDRAWAL.ID.eq(id))
        return if (forUpdate) {
            select.forUpdate().of(SAVINGS_WITHDRAWAL).fetchOne { it.toWithdrawal() }
        } else {
            select.fetchOne { it.toWithdrawal() }
        }
    }

    override fun page(
        scope: FamilyScope,
        filter: WithdrawalFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<SavingsWithdrawal> {
        val conditions =
            listOfNotNull(
                visibleDepositAccounts(visibleBranchIds),
                filter.accountId?.let(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID::eq),
                filter.status?.let { SAVINGS_WITHDRAWAL.STATUS.eq(it.name) },
            )
        val select = select(scope, DSL.and(conditions))
        return DepositPage(
            totalItems = dsl.fetchCount(select).toLong(),
            items =
                select
                    .orderBy(SAVINGS_WITHDRAWAL.CREATED_AT.desc(), SAVINGS_WITHDRAWAL.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toWithdrawal() },
        )
    }

    override fun countInMonthOf(
        account: DepositAccount,
        date: LocalDate,
    ): Int {
        val first = date.withDayOfMonth(1)
        return dsl.fetchCount(
            dsl
                .selectOne()
                .from(SAVINGS_WITHDRAWAL)
                .join(DEPOSIT_MOVEMENT)
                .on(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(SAVINGS_WITHDRAWAL.ORGANISATION_ID))
                .and(DEPOSIT_MOVEMENT.ID.eq(SAVINGS_WITHDRAWAL.MOVEMENT_ID))
                .where(SAVINGS_WITHDRAWAL.ORGANISATION_ID.eq(account.organisationId))
                .and(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID.eq(account.id))
                .and(SAVINGS_WITHDRAWAL.STATUS.eq(WithdrawalStatus.POSTED.name))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.ge(first))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.lt(first.plusMonths(1))),
        )
    }

    private fun paid(payment: WithdrawalPayment): Map<Field<*>, Any?> =
        mapOf(
            SAVINGS_WITHDRAWAL.STATUS to WithdrawalStatus.POSTED.name,
            SAVINGS_WITHDRAWAL.CHANNEL to payment.channel.name,
            SAVINGS_WITHDRAWAL.SIGNED_BY to
                payment.signedBy
                    .takeIf { it.isNotEmpty() }
                    ?.sorted()
                    ?.toTypedArray<UUID?>(),
            SAVINGS_WITHDRAWAL.MOVEMENT_ID to payment.movementId,
            SAVINGS_WITHDRAWAL.PAYOUT_ID to payment.payoutId,
        )

    private fun insert(
        account: DepositAccount,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): SavingsWithdrawal {
        val now = DSL.currentOffsetDateTime()
        val id =
            dsl
                .insertInto(SAVINGS_WITHDRAWAL)
                .set(values)
                .set(SAVINGS_WITHDRAWAL.ORGANISATION_ID, account.organisationId)
                .set(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID, account.id)
                .set(SAVINGS_WITHDRAWAL.DEPOSIT_FAMILY, account.family.name)
                .set(SAVINGS_WITHDRAWAL.CREATED_AT, now)
                .set(SAVINGS_WITHDRAWAL.CREATED_BY, actorId)
                .set(SAVINGS_WITHDRAWAL.UPDATED_AT, now)
                .set(SAVINGS_WITHDRAWAL.UPDATED_BY, actorId)
                .returning(SAVINGS_WITHDRAWAL.ID)
                .fetchSingle()
                .id
        val scope = FamilyScope(account.organisationId, account.family)
        return checkNotNull(find(scope, checkNotNull(id), forUpdate = false))
    }

    private fun change(
        withdrawal: SavingsWithdrawal,
        actorId: UUID,
        values: Map<out Field<*>, Any?>,
    ): SavingsWithdrawal {
        write(
            withdrawal.organisationId,
            withdrawal.id,
            actorId,
            WithdrawalStatus.NOTICE,
            values,
        )
        return dsl
            .selectWithdrawals(withdrawal.organisationId, SAVINGS_WITHDRAWAL.ID.eq(withdrawal.id))
            .fetchSingle { it.toWithdrawal() }
    }

    private fun write(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
        from: WithdrawalStatus,
        values: Map<out Field<*>, Any?>,
    ) {
        val changed =
            dsl
                .update(SAVINGS_WITHDRAWAL)
                .set(values)
                .set(SAVINGS_WITHDRAWAL.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(SAVINGS_WITHDRAWAL.UPDATED_BY, actorId)
                .set(SAVINGS_WITHDRAWAL.ROW_VERSION, SAVINGS_WITHDRAWAL.ROW_VERSION.plus(1))
                .where(SAVINGS_WITHDRAWAL.ORGANISATION_ID.eq(organisationId))
                .and(SAVINGS_WITHDRAWAL.ID.eq(id))
                .and(SAVINGS_WITHDRAWAL.STATUS.eq(from.name))
                .execute()
        check(changed == 1) { "The withdrawal is not ${from.name}." }
    }

    private fun select(
        scope: FamilyScope,
        condition: Condition,
    ) = dsl.selectWithdrawals(scope.organisationId, scope.ofFamily().and(condition))
}

/** Withdrawals with the account they are of, scoped to one tenant. */
private fun DSLContext.selectWithdrawals(
    organisationId: UUID,
    condition: Condition,
): SelectConditionStep<out Record> =
    select(
        SAVINGS_WITHDRAWAL.asterisk(),
        DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
        DEPOSIT_ACCOUNT.MEMBER_ID,
        DEPOSIT_ACCOUNT.BRANCH_ID,
        DEPOSIT_PRODUCT.CURRENCY_CODE,
    ).from(SAVINGS_WITHDRAWAL)
        .join(DEPOSIT_ACCOUNT)
        .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(SAVINGS_WITHDRAWAL.ORGANISATION_ID))
        .and(DEPOSIT_ACCOUNT.ID.eq(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID))
        .join(DEPOSIT_PRODUCT)
        .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
        .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
        .where(SAVINGS_WITHDRAWAL.ORGANISATION_ID.eq(organisationId))
        .and(condition)

private fun Record.toWithdrawal() =
    SavingsWithdrawal(
        id = checkNotNull(get(SAVINGS_WITHDRAWAL.ID)),
        organisationId = checkNotNull(get(SAVINGS_WITHDRAWAL.ORGANISATION_ID)),
        depositAccountId = checkNotNull(get(SAVINGS_WITHDRAWAL.DEPOSIT_ACCOUNT_ID)),
        accountNumber = checkNotNull(get(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)),
        memberId = checkNotNull(get(DEPOSIT_ACCOUNT.MEMBER_ID)),
        branchId = checkNotNull(get(DEPOSIT_ACCOUNT.BRANCH_ID)),
        currencyCode = checkNotNull(get(DEPOSIT_PRODUCT.CURRENCY_CODE)),
        amount = checkNotNull(get(SAVINGS_WITHDRAWAL.AMOUNT)),
        status = WithdrawalStatus.valueOf(checkNotNull(get(SAVINGS_WITHDRAWAL.STATUS))),
        notice =
            get(SAVINGS_WITHDRAWAL.NOTICE_GIVEN_ON)?.let {
                WithdrawalNotice(it, checkNotNull(get(SAVINGS_WITHDRAWAL.AVAILABLE_ON)))
            },
        payment =
            get(SAVINGS_WITHDRAWAL.MOVEMENT_ID)?.let {
                WithdrawalPayment(
                    movementId = it,
                    payoutId = checkNotNull(get(SAVINGS_WITHDRAWAL.PAYOUT_ID)),
                    channel =
                        PayoutChannel.valueOf(checkNotNull(get(SAVINGS_WITHDRAWAL.CHANNEL))),
                    signedBy =
                        get(SAVINGS_WITHDRAWAL.SIGNED_BY)?.filterNotNull()?.toSet().orEmpty(),
                )
            },
        requestedBy = checkNotNull(get(SAVINGS_WITHDRAWAL.CREATED_BY)),
        requestedAt = checkNotNull(get(SAVINGS_WITHDRAWAL.CREATED_AT)).toInstant(),
        rowVersion = checkNotNull(get(SAVINGS_WITHDRAWAL.ROW_VERSION)),
    )
