package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.interest.InterestDay
import com.finaxis.platform.deposits.application.interest.InterestRunReader
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.InterestRunStatus
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.INTEREST_ACCRUAL_RUN
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** The days of a product's interest (`V130`), as people read them. */
@Component
class JooqInterestRunReader(
    private val dsl: DSLContext,
) : InterestRunReader {
    override fun page(
        scope: FamilyScope,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<InterestDay> {
        val ofProduct =
            INTEREST_ACCRUAL_RUN.ORGANISATION_ID
                .eq(scope.organisationId)
                .and(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID.eq(productId))
        val items =
            dsl
                .select(INTEREST_ACCRUAL_RUN, DEPOSIT_PRODUCT.CURRENCY_CODE)
                .from(INTEREST_ACCRUAL_RUN)
                .join(DEPOSIT_PRODUCT)
                .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(INTEREST_ACCRUAL_RUN.ORGANISATION_ID))
                .and(DEPOSIT_PRODUCT.ID.eq(INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID))
                .where(ofProduct)
                .and(DEPOSIT_PRODUCT.DEPOSIT_FAMILY.eq(scope.family.name))
                .orderBy(INTEREST_ACCRUAL_RUN.ACCRUED_ON.desc(), INTEREST_ACCRUAL_RUN.ID.desc())
                .limit(size)
                .offset(page.toLong() * size)
                .fetch {
                    val run = it.value1()
                    val posted =
                        run.carriedOut?.let { left ->
                            checkNotNull(run.carriedIn) + checkNotNull(run.totalAccrued) - left
                        }
                    InterestDay(
                        id = checkNotNull(run.id),
                        branchId = checkNotNull(run.branchId),
                        accruedOn = checkNotNull(run.accruedOn),
                        status = InterestRunStatus.valueOf(checkNotNull(run.status)),
                        accounts = checkNotNull(run.accounts),
                        posted = posted ?: BigDecimal.ZERO,
                        notTakenBack = checkNotNull(run.notTakenBack),
                        currencyCode = checkNotNull(it.value2()),
                        journalEntryId = run.journalEntryId,
                    )
                }
        return DepositPage(items, dsl.fetchCount(INTEREST_ACCRUAL_RUN, ofProduct).toLong())
    }

    override fun unpaid(organisationId: UUID): Long =
        dsl
            .fetchCount(
                dsl
                    .selectDistinct(
                        INTEREST_ACCRUAL_RUN.DEPOSIT_PRODUCT_ID,
                        INTEREST_ACCRUAL_RUN.BRANCH_ID,
                    ).from(INTEREST_ACCRUAL_RUN)
                    .where(INTEREST_ACCRUAL_RUN.ORGANISATION_ID.eq(organisationId))
                    .and(INTEREST_ACCRUAL_RUN.STATUS.eq(InterestRunStatus.PAYMENT_DUE.name)),
            ).toLong()
}
