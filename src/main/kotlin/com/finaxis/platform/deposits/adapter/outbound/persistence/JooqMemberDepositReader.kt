package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.MemberDeposit
import com.finaxis.platform.deposits.application.account.MemberDepositReader
import com.finaxis.platform.deposits.domain.DepositMovementType
import com.finaxis.platform.deposits.domain.MonthlyAmount
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Reads all that members hold (`V127`): three queries, however many members and accounts. */
@Component
class JooqMemberDepositReader(
    private val dsl: DSLContext,
) : MemberDepositReader {
    override fun ofEach(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, List<MemberDeposit>> {
        val accounts =
            dsl
                .selectDepositAccounts(organisationId, DEPOSIT_ACCOUNT.MEMBER_ID.`in`(memberIds))
                .orderBy(DEPOSIT_ACCOUNT.ID)
                .fetch { it.toDepositAccount() }
        if (accounts.isEmpty()) return emptyMap()
        val ids = accounts.map { it.id }
        val plans = plans(organisationId, ids)
        val contributed = contributed(organisationId, ids)
        return accounts
            .map {
                MemberDeposit(
                    it,
                    plans[it.id].orEmpty(),
                    contributed[it.id] ?: BigDecimal.ZERO,
                )
            }.groupBy { it.account.memberId }
    }

    private fun plans(
        organisationId: UUID,
        accountIds: List<UUID>,
    ): Map<UUID, List<MonthlyAmount>> {
        val plan = DEPOSIT_CONTRIBUTION_PLAN
        return dsl
            .select(plan.DEPOSIT_ACCOUNT_ID, plan.EFFECTIVE_FROM, plan.MONTHLY_AMOUNT)
            .from(plan)
            .where(plan.ORGANISATION_ID.eq(organisationId))
            .and(plan.DEPOSIT_ACCOUNT_ID.`in`(accountIds))
            .orderBy(plan.EFFECTIVE_FROM, plan.ID)
            .fetch()
            .groupBy(
                { checkNotNull(it.value1()) },
                { MonthlyAmount(checkNotNull(it.value2()), checkNotNull(it.value3())) },
            )
    }

    private fun contributed(
        organisationId: UUID,
        accountIds: List<UUID>,
    ): Map<UUID, BigDecimal> {
        val reversal = DEPOSIT_MOVEMENT.`as`("reversal")
        return dsl
            .select(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, DSL.sum(DEPOSIT_MOVEMENT.AMOUNT))
            .from(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.`in`(accountIds))
            .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.`in`(CONTRIBUTIONS))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(reversal)
                    .where(reversal.ORGANISATION_ID.eq(DEPOSIT_MOVEMENT.ORGANISATION_ID))
                    .and(reversal.REVERSES_MOVEMENT_ID.eq(DEPOSIT_MOVEMENT.ID)),
            ).groupBy(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID)
            .fetch()
            .associate { checkNotNull(it.value1()) to checkNotNull(it.value2()) }
    }

    private companion object {
        val CONTRIBUTIONS =
            listOf(DepositMovementType.CREDIT.name, DepositMovementType.TRANSFER_IN.name)
    }
}
