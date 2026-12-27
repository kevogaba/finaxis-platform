package com.finaxis.platform.common.payments

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Why an employer did not pay for a member what it was asked to. */
enum class DeductionVarianceKind {
    /** Less than asked. */
    SHORT,

    /** More than asked. */
    EXCESS,

    /** Nothing. */
    STOPPED,

    /** The member works there no longer. */
    LEFT_EMPLOYMENT,
}

/** One month in which an employer paid something else than it was asked to for a member. */
data class DeductionVariance(
    val employerId: UUID,
    /** The first day of the month. */
    val period: LocalDate,
    val kind: DeductionVarianceKind,
    val expected: BigDecimal,
    val credited: BigDecimal,
    val currencyCode: String,
) {
    override fun toString(): String = "DeductionVariance(period=$period, kind=$kind)"
}

/**
 * How a product follows up a member whose employer did not deduct as asked (#581, ADR 0067 M15),
 * such as a lender whose instalment was stopped. It checks no permission.
 */
fun interface DeductionVariances {
    /**
     * What differs in the months from [from] on, the latest month first: by the last file of each
     * month that everybody was credited from.
     */
    fun of(
        organisationId: UUID,
        memberId: UUID,
        from: LocalDate,
    ): List<DeductionVariance>
}
