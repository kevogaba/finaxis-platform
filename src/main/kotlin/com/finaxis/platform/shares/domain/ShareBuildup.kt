package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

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

    /**
     * What such a member should pay in the month of [today] (ADR 0067 O9): all they are behind
     * with, and the rest of the minimum in equal parts over the months left before the one it is
     * due in, rounded up, so that the last one pays what remains. Without a build-up period only
     * what is overdue is asked for.
     */
    fun expected(
        admittedOn: LocalDate,
        firstPaidOn: LocalDate?,
        paid: BigDecimal,
        today: LocalDate,
    ): BigDecimal {
        val behind = arrears(admittedOn, firstPaidOn, paid, today)?.shortfall ?: BigDecimal.ZERO
        val rest = (minimum - paid - behind).max(BigDecimal.ZERO)
        if (months == null || rest.signum() == 0) return behind
        val dueIn = YearMonth.from((firstPaidOn ?: admittedOn).plusMonths(months))
        val left = ChronoUnit.MONTHS.between(YearMonth.from(today), dueIn).coerceAtLeast(1)
        return behind + ShareAmounts.shareOf(rest, left, currencyCode).min(rest)
    }

    private fun initial(): BigDecimal? =
        initialPercent?.let { ShareAmounts.partOf(minimum, it, currencyCode) }
}
