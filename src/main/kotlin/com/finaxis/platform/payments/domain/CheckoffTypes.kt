package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.ObligationType
import java.math.BigDecimal
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** How far the deductions of one employer and month have come (ADR 0067 M15). */
enum class CheckoffCycleStatus {
    /** Has no schedule. */
    OPEN,

    /** The schedule was asked for and is being built. */
    BUILDING,

    /** The schedule can be sent to the employer. */
    SCHEDULED,

    /** The employer said what it deducted. */
    REMITTED,

    /** Everyone the employer paid for was credited. */
    RECONCILED,

    /** Over. */
    CLOSED,
}

/** Why a schedule could not be built. */
enum class CheckoffFailure {
    /** No member with a payroll number has anything to pay. */
    NOTHING_EXPECTED,

    /** The character set of the file profile cannot hold a name. */
    NOT_ENCODABLE,

    /** The employer has more staff than one file takes. */
    TOO_MANY_MEMBERS,
}

/** Why a member is not in the file. */
enum class CheckoffExclusion {
    /** Works there no longer. */
    LEFT_EMPLOYER,

    /** Is no longer a member, or was recorded as dead. */
    NOT_ACTIVE,

    /** The society does not know their payroll number. */
    NO_PAYROLL_NUMBER,
}

/** What a member should pay to one obligation in the month. */
data class CheckoffExpectation(
    val type: ObligationType,
    val reference: String,
    val amount: BigDecimal,
    /** The part of [amount] that was payable before. */
    val overdue: BigDecimal,
)

/** One line of a schedule: an [expectation], or why there is none. Exactly one is set. */
data class CheckoffLine(
    val memberId: UUID,
    val expectation: CheckoffExpectation?,
    val exclusion: CheckoffExclusion?,
)

/** The dates of a check-off month. */
object CheckoffPeriods {
    /** The first day of the month of [date]. */
    fun of(date: LocalDate): LocalDate = date.withDayOfMonth(1)

    /** The last day of the month that starts on [period]. */
    fun lastDayOf(period: LocalDate): LocalDate = period.plusMonths(1).minusDays(1)

    /** Whether a cycle may be opened for [period] on [today]: this month's or the next one's. */
    fun isOpenable(
        period: LocalDate,
        today: LocalDate,
    ): Boolean = period.dayOfMonth == 1 && ChronoUnit.MONTHS.between(of(today), period) in 0..1

    /** The date whose obligations and staff a schedule states: today, or the month's first day. */
    fun asOf(
        period: LocalDate,
        today: LocalDate,
    ): LocalDate = maxOf(period, today)
}
