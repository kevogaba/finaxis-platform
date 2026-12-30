package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** From the balance [from], [rate] percent a year. */
data class RateTier(
    val from: BigDecimal,
    val rate: BigDecimal,
)

/** What a savings account is charged; null for what is free. */
data class DepositCharges(
    val withdrawal: BigDecimal? = null,
    val monthly: BigDecimal? = null,
    val belowMinimum: BigDecimal? = null,
) {
    /** Those that are charged. */
    fun stated(): List<BigDecimal> = listOfNotNull(withdrawal, monthly, belowMinimum)
}

/** What is charged once a month is over (ADR 0068 N8). */
enum class MonthChargeKind {
    /** For keeping the account. */
    MONTHLY,

    /** For ending the month below the least the account should hold. */
    BELOW_MINIMUM,
}

/**
 * The terms a version states, from [effectiveFrom] until a successor starts. Which of them a
 * product may state is its family's and its type's: [FamilyPolicy.problemWith].
 */
data class DepositTerms(
    val effectiveFrom: LocalDate,
    val dayCount: DayCount,
    val interestPayment: InterestPayment,
    val mappingSetId: UUID,
    val rateTiers: List<RateTier> = emptyList(),
    val tierMethod: TierMethod? = null,
    val minimumInterestBalance: BigDecimal = BigDecimal.ZERO,
    val minimumBalance: BigDecimal = BigDecimal.ZERO,
    val withdrawalLimitCount: Int? = null,
    val withdrawalsFrom: Int? = null,
    val withdrawalsTo: Int? = null,
    val charges: DepositCharges? = null,
    val dormancyMonths: Int? = null,
    val termMonthsMin: Int? = null,
    val termMonthsMax: Int? = null,
    val callNoticeDays: Int? = null,
    val earlyInterestPercent: BigDecimal? = null,
)
