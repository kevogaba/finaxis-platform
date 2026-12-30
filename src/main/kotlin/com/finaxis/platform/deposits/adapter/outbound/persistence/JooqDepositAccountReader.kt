package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.account.ContributionPlan
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountFilter
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositMovement
import com.finaxis.platform.deposits.application.account.WindowBalances
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.jooq.tables.records.DepositContributionPlanRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The reads of `deposit_account`, its movements and its plans (`V127`). */
@Component
class JooqDepositAccountReader(
    private val dsl: DSLContext,
) : DepositAccountReader {
    override fun account(
        scope: FamilyScope,
        id: UUID,
        visibleBranchIds: Set<UUID>?,
    ): DepositAccount? =
        dsl
            .selectDepositAccounts(
                scope.organisationId,
                DEPOSIT_ACCOUNT.ID
                    .eq(id)
                    .and(scope.ofFamily())
                    .and(visibleDepositAccounts(visibleBranchIds)),
            ).fetchOne { it.toDepositAccount() }

    override fun accounts(
        scope: FamilyScope,
        filter: DepositAccountFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositAccount> {
        val matches =
            DSL.and(
                listOfNotNull(
                    scope.ofFamily(),
                    visibleDepositAccounts(visibleBranchIds),
                    filter.memberId?.let(DEPOSIT_ACCOUNT.MEMBER_ID::eq),
                    filter.productId?.let(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID::eq),
                    filter.branchId?.let(DEPOSIT_ACCOUNT.BRANCH_ID::eq),
                    filter.status?.let { DEPOSIT_ACCOUNT.STATUS.eq(it.name) },
                    filter.number?.let {
                        DEPOSIT_ACCOUNT.ACCOUNT_NUMBER
                            .eq(it.number)
                            .or(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER.startsWith(it.memberStem))
                    },
                ),
            )
        return DepositPage(
            items =
                dsl
                    .selectDepositAccounts(scope.organisationId, matches)
                    .orderBy(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toDepositAccount() },
            totalItems =
                dsl
                    .fetchCount(
                        DEPOSIT_ACCOUNT,
                        DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(scope.organisationId).and(matches),
                    ).toLong(),
        )
    }

    override fun movements(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<DepositMovement> {
        val ofAccount =
            DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID
                .eq(accountId)
                .and(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY.eq(scope.family.name))
        return DepositPage(
            items =
                dsl
                    .selectDepositMovements(scope.organisationId, ofAccount)
                    .orderBy(DEPOSIT_MOVEMENT.VALUE_DATE.desc(), DEPOSIT_MOVEMENT.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { toDepositMovement(it.value1(), it.value2()) },
            totalItems =
                dsl
                    .fetchCount(
                        DEPOSIT_MOVEMENT,
                        DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(scope.organisationId).and(ofAccount),
                    ).toLong(),
        )
    }

    override fun plans(
        scope: FamilyScope,
        accountId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<ContributionPlan> {
        val plan = DEPOSIT_CONTRIBUTION_PLAN
        val ofAccount =
            plan.ORGANISATION_ID
                .eq(scope.organisationId)
                .and(plan.DEPOSIT_ACCOUNT_ID.eq(accountId))
                .and(plan.DEPOSIT_FAMILY.eq(scope.family.name))
        return DepositPage(
            items =
                dsl
                    .selectFrom(plan)
                    .where(ofAccount)
                    .orderBy(plan.EFFECTIVE_FROM.desc(), plan.ID.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toPlan() },
            totalItems = dsl.fetchCount(plan, ofAccount).toLong(),
        )
    }

    override fun balances(
        scope: FamilyScope,
        accountIds: Set<UUID>,
        from: LocalDate,
        to: LocalDate,
    ): Map<UUID, WindowBalances> {
        val movement = DEPOSIT_MOVEMENT
        val opening = DSL.sum(movement.AMOUNT).filterWhere(movement.VALUE_DATE.lt(from))
        val closing = DSL.sum(movement.AMOUNT)
        val moved =
            dsl
                .select(movement.DEPOSIT_ACCOUNT_ID, opening, closing)
                .from(movement)
                .where(movement.ORGANISATION_ID.eq(scope.organisationId))
                .and(movement.DEPOSIT_FAMILY.eq(scope.family.name))
                .and(movement.DEPOSIT_ACCOUNT_ID.`in`(accountIds))
                .and(movement.VALUE_DATE.le(to))
                .groupBy(movement.DEPOSIT_ACCOUNT_ID)
                .fetch {
                    // The sum of no rows is null.
                    checkNotNull(it.value1()) to
                        WindowBalances(
                            it.value2() ?: BigDecimal.ZERO,
                            it.value3() ?: BigDecimal.ZERO,
                        )
                }.toMap()
        return accountIds.associateWith { moved[it] ?: NOTHING_HELD }
    }

    private companion object {
        val NOTHING_HELD = WindowBalances(BigDecimal.ZERO, BigDecimal.ZERO)
    }
}

/** The plan a row holds. */
internal fun DepositContributionPlanRecord.toPlan() =
    ContributionPlan(
        id = checkNotNull(id),
        depositAccountId = checkNotNull(depositAccountId),
        monthlyAmount = checkNotNull(monthlyAmount),
        effectiveFrom = checkNotNull(effectiveFrom),
        createdAt = checkNotNull(createdAt).toInstant(),
        createdBy = createdBy,
    )
