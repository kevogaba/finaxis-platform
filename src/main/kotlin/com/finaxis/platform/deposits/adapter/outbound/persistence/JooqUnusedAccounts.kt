package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.unclaimed.UnusedAccount
import com.finaxis.platform.deposits.application.unclaimed.UnusedAccounts
import com.finaxis.platform.deposits.application.unclaimed.UnusedScan
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_TERM
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Finds savings accounts nobody uses, from `deposit_balance.last_member_activity_on` (`V127`) and
 * the terms (`V133`); tenant-scoped throughout.
 */
@Component
class JooqUnusedAccounts(
    private val dsl: DSLContext,
) : UnusedAccounts {
    override fun nextUnused(
        scan: UnusedScan,
        after: UUID?,
        limit: Int,
    ): List<UnusedAccount> =
        next(
            scan,
            DSL.greatest(SEEN, LAST_TERM_END),
            DEPOSIT_ACCOUNT.STATUS
                .eq(DepositAccountStatus.OPEN.name)
                .and(DSL.notExists(terms(RUNNING))),
            after,
            limit,
        )

    override fun nextUnclaimed(
        scan: UnusedScan,
        renewing: Boolean,
        after: UUID?,
        limit: Int,
    ): List<UnusedAccount> {
        val inTerm =
            if (renewing) {
                DSL.exists(terms(RUNNING.and(DEPOSIT_TERM.ROLLED_FROM_TERM_ID.isNotNull)))
            } else {
                DSL.notExists(terms(RUNNING))
            }
        return next(
            scan,
            if (renewing) FIRST_TERM_END else DSL.greatest(SEEN, LAST_TERM_END),
            DEPOSIT_ACCOUNT.STATUS
                .`in`(DepositAccountStatus.OPEN.name, DepositAccountStatus.DORMANT.name)
                .and(DEPOSIT_BALANCE.LEDGER_BALANCE.gt(BigDecimal.ZERO))
                .and(inTerm)
                .and(DSL.notExists(HOLDS))
                .and(DSL.not(unclaimedCaseOpen())),
            after,
            limit,
        )
    }

    /** The accounts that suit [condition], whose months since [silentFrom] are over, locked. */
    private fun next(
        scan: UnusedScan,
        silentFrom: Field<LocalDate?>,
        condition: Condition,
        after: UUID?,
        limit: Int,
    ): List<UnusedAccount> {
        val over =
            DSL
                .field(
                    "{0} + pg_catalog.make_interval(months => {1})",
                    SQLDataType.LOCALDATETIME,
                    silentFrom,
                    DSL.inline(scan.months.toInt()),
                ).cast(SQLDataType.LOCALDATE)
        val found =
            dsl
                .select(DEPOSIT_ACCOUNT.ID, over)
                .from(DEPOSIT_ACCOUNT)
                .join(DEPOSIT_BALANCE)
                .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(scan.organisationId))
                .and(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq(FamilyPolicy.unclaimed.family.name))
                .and(
                    scan.productId?.let(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID::eq)
                        ?: DSL.noCondition(),
                ).and(after?.let(DEPOSIT_ACCOUNT.ID::gt) ?: DSL.noCondition())
                .and(condition)
                .and(over.le(scan.today))
                .orderBy(DEPOSIT_ACCOUNT.ID)
                .limit(limit)
                .forUpdate()
                .of(DEPOSIT_ACCOUNT, DEPOSIT_BALANCE)
                .fetch()
                .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
        if (found.isEmpty()) return emptyList()
        return dsl
            .selectDepositAccounts(scan.organisationId, DEPOSIT_ACCOUNT.ID.`in`(found.keys))
            .orderBy(DEPOSIT_ACCOUNT.ID)
            .fetch { it.toDepositAccount() }
            .map { UnusedAccount(it, found.getValue(it.id)) }
    }

    private companion object {
        /** When the member was last seen: `GREATEST` passes over an account never used. */
        val SEEN: Field<LocalDate?> =
            DSL.greatest(DEPOSIT_ACCOUNT.OPENED_ON, DEPOSIT_BALANCE.LAST_MEMBER_ACTIVITY_ON)

        val RUNNING: Condition = DEPOSIT_TERM.STATUS.eq(DepositTermStatus.RUNNING.name)

        val HOLDS =
            DSL
                .selectOne()
                .from(DEPOSIT_HOLD)
                .where(DEPOSIT_HOLD.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .and(DEPOSIT_HOLD.STATUS.eq(DepositHoldStatus.ACTIVE.name))

        /** The money was free again once the last term ended. */
        val LAST_TERM_END: Field<LocalDate?> =
            DSL
                .select(DSL.max(DEPOSIT_TERM.ENDED_ON))
                .from(DEPOSIT_TERM)
                .where(DEPOSIT_TERM.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .asField()

        /** The first term that ended without word from the member; null while none did. */
        val FIRST_TERM_END: Field<LocalDate?> =
            DSL
                .select(DSL.min(DEPOSIT_TERM.ENDED_ON))
                .from(DEPOSIT_TERM)
                .where(DEPOSIT_TERM.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .and(DEPOSIT_TERM.ENDED_ON.ge(SEEN))
                .asField()

        fun terms(condition: Condition) =
            DSL
                .selectOne()
                .from(DEPOSIT_TERM)
                .where(DEPOSIT_TERM.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                .and(DEPOSIT_TERM.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                .and(condition)
    }
}
