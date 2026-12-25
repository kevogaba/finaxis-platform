package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.time.LocalDate

/** What a member has to have paid for their compulsory shares, and by when (ADR 0064 S8). */
enum class ShareBuildupMilestone {
    /** The part of the minimum that is due from admission. */
    INITIAL,

    /** The whole minimum, due when the build-up period has run. */
    FULL,
}

/** What [milestone] asks of a member who has not paid it: [required] since [dueOn]. */
data class ShareBuildupArrears(
    val milestone: ShareBuildupMilestone,
    val dueOn: LocalDate,
    val required: BigDecimal,
    val paid: BigDecimal,
) {
    /** What is still to pay. */
    val shortfall: BigDecimal = required - paid
}

/**
 * A society's build-up rule on one day (ADR 0064 S8, S15): the [minimum] every member holds,
 * [initialPercent] of it from admission, and all of it [months] after their first payment. Null is
 * a milestone neither the law nor the by-laws state.
 */
data class ShareBuildup(
    val minimum: BigDecimal,
    val currencyCode: String,
    val initialPercent: BigDecimal?,
    val months: Long?,
) {
    /**
     * What a member admitted on [admittedOn], who first paid on [firstPaidOn] and has paid [paid],
     * is behind with on [today]; null when nothing is. The later milestone counts when both do. A
     * member who never paid counts from admission, so that not paying never buys time.
     */
    fun arrears(
        admittedOn: LocalDate,
        firstPaidOn: LocalDate?,
        paid: BigDecimal,
        today: LocalDate,
    ): ShareBuildupArrears? {
        val fullOn = months?.let { (firstPaidOn ?: admittedOn).plusMonths(it) }
        return when {
            paid >= minimum -> {
                null
            }

            fullOn != null && fullOn.isBefore(today) -> {
                ShareBuildupArrears(ShareBuildupMilestone.FULL, fullOn, minimum, paid)
            }

            else -> {
                initial()?.takeIf { paid < it }?.let {
                    ShareBuildupArrears(ShareBuildupMilestone.INITIAL, admittedOn, it, paid)
                }
            }
        }
    }

    private fun initial(): BigDecimal? =
        initialPercent?.let { ShareAmounts.partOf(minimum, it, currencyCode) }
}
