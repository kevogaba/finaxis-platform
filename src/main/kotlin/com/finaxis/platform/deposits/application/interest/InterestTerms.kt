package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositTerms
import java.time.LocalDate

/** The terms of a scope's product on each day, each read once. */
class InterestTerms(
    private val scope: InterestScope,
    private val versions: DepositProductVersionStore,
) {
    private val byDay = mutableMapOf<LocalDate, DepositTerms?>()

    /** The terms in force on [day], or null before the product's first. */
    fun on(day: LocalDate): DepositTerms? =
        byDay.getOrPut(day) {
            versions
                .inForce(
                    FamilyScope(scope.organisationId, scope.family),
                    scope.productId,
                    day,
                )?.terms
        }
}
