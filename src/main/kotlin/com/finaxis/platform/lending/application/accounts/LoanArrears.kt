package com.finaxis.platform.lending.application.accounts

import java.math.BigDecimal
import java.util.UUID

private const val MONTH = 30
private const val QUARTER = 90
private const val HALF_YEAR = 180

/** How late a loan is, in the bands the list of late loans is read by. */
enum class ArrearsBand(
    val fromDays: Int,
    /** The last day of the band; null for the one without an end. */
    val toDays: Int?,
) {
    /** Up to a month. */
    DAYS_1_TO_30(1, MONTH),

    /** Up to three months. */
    DAYS_31_TO_90(MONTH + 1, QUARTER),

    /** Up to half a year. */
    DAYS_91_TO_180(QUARTER + 1, HALF_YEAR),

    /** Longer. */
    OVER_180_DAYS(HALF_YEAR + 1, null),
}

/** The late loans of one band and currency, added up. */
data class LoanArrears(
    val band: ArrearsBand,
    val currencyCode: String,
    val loans: Long,
    /** What is due and not paid. */
    val overdue: BigDecimal,
    /** All the principal still owed on these loans. */
    val outstandingPrincipal: BigDecimal,
) {
    override fun toString(): String = "LoanArrears(band=$band, loans=$loans)"
}

/** Adds the late loans of a tenant up. It checks no permission. */
interface LoanArrearsStore {
    /** One row for each band and currency with a late loan, of [branches] unless it is null. */
    fun summary(
        organisationId: UUID,
        branches: Set<UUID>?,
    ): List<LoanArrears>
}
