package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Proves the accounts of [policy]'s family against that family's control account (#591, ADR 0068
 * D2). Each family has a proof of its own and reads no row of the other, so a mismatch in one is
 * never hidden by the other or reported against it. The aggregate sums movements, which have dates;
 * the balances kept beside them have none, so [positionViolations] compares those with the
 * movements. It reads on the transaction accounting calls it in, whose snapshot the proof is of.
 */
abstract class DepositProof(
    private val policy: FamilyPolicy,
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    override fun supports(kind: ControlSubledgerKind) = kind == policy.controlKind

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val held = DSL.sum(DEPOSIT_MOVEMENT.AMOUNT)
        val accounts = DSL.countDistinct(DEPOSIT_ACCOUNT.ID)
        val row =
            dsl
                .select(held, accounts)
                .from(DEPOSIT_MOVEMENT)
                .join(DEPOSIT_ACCOUNT)
                .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
                .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID))
                .join(DEPOSIT_PRODUCT)
                .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID))
                .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(query.organisationId))
                .and(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY.eq(policy.family.name))
                .and(DEPOSIT_MOVEMENT.VALUE_DATE.le(query.asOfDate))
                .and(DEPOSIT_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
                .and(
                    query.branchId?.let { DEPOSIT_ACCOUNT.BRANCH_ID.eq(it) } ?: DSL.noCondition(),
                ).fetchSingle()
        // The sum of no rows is null: the scope has no positions.
        return row.get(held)?.let {
            SubledgerAggregate(
                balance = it.negate(),
                currencyCode = query.currencyCode,
                positionCount = row.get(accounts).toLong(),
            )
        }
    }

    /**
     * Accounts whose balance is not what their movements add up to, and accounts that hold less
     * than is pledged of them. A legal order may name more than an account has.
     */
    override fun positionViolations(organisationId: UUID): Int =
        accountsWhere(organisationId) {
            DEPOSIT_BALANCE.LEDGER_BALANCE.isDistinctFrom(movedOnAccount())
        } +
            accountsWhere(organisationId) { DEPOSIT_BALANCE.LEDGER_BALANCE.lt(pledgedOnAccount()) }

    private fun accountsWhere(
        organisationId: UUID,
        wrong: () -> Condition,
    ): Int =
        dsl.fetchCount(
            dsl
                .select(DEPOSIT_ACCOUNT.ID)
                .from(DEPOSIT_ACCOUNT)
                .leftJoin(DEPOSIT_BALANCE)
                .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq(policy.family.name))
                .and(wrong()),
        )

    private fun movedOnAccount(): Field<BigDecimal?> =
        DSL.field(
            dsl
                .select(DSL.coalesce(DSL.sum(DEPOSIT_MOVEMENT.AMOUNT), BigDecimal.ZERO))
                .from(DEPOSIT_MOVEMENT)
                .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID)),
        )

    private fun pledgedOnAccount(): Field<BigDecimal?> =
        DSL.field(
            dsl
                .select(DSL.coalesce(DSL.sum(DEPOSIT_HOLD.AMOUNT), BigDecimal.ZERO))
                .from(DEPOSIT_HOLD)
                .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .and(DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name))
                .and(DEPOSIT_HOLD.HOLD_KIND.ne(DepositHoldKind.LEGAL.name)),
        )
}

/** The proof of the non-withdrawable deposits. */
@Component
class BosaDepositProof(
    dsl: DSLContext,
) : DepositProof(BosaPolicy, dsl) {
    override val providerName = "member-deposits"
}

/** The proof of the withdrawable savings. */
@Component
class SavingsDepositProof(
    dsl: DSLContext,
) : DepositProof(SavingsPolicy, dsl) {
    override val providerName = "savings-deposits"
}
