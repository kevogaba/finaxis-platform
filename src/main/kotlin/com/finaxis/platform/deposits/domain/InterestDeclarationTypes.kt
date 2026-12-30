package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.util.Currency

/** What a declaration of interest states a rate for; `V131`'s `chk_rebate_declaration_kind`. */
enum class DeclarationKind {
    /** One fiscal year: every account of the product gets its share. */
    YEAR,

    /** What a member who leaves gets for the days no declared year covers yet. */
    INTERIM,
}

/** The states of a declaration; `V131`'s `chk_rebate_declaration_status`. */
enum class DeclarationStatus {
    /** The shares of a year are being worked out. */
    DRAFT,

    /** Awaiting a second person. */
    PENDING,

    /** Approved: a year's interest is being posted, an interim rate is in force. */
    APPROVED,

    /** Owed to the members, who are paid once the general meeting has agreed. */
    POSTED,

    /** Being paid; what could not be is still owed. */
    PAYING,

    /** Every member was paid. */
    PAID,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Given up by the person who declared it. */
    WITHDRAWN,

    /** Taken back whole, before anyone was paid. */
    REVERSED,
    ;

    /** Whether members are owed what the declaration posted. */
    val payable: Boolean
        get() = this == POSTED || this == PAYING
}

/** What a year's interest is worked out on; `V131`'s `chk_rebate_declaration_basis`. */
enum class YearlyBasis {
    /** The balance when the year ended. */
    YEAR_END_BALANCE,

    /** The average of the month-end balances of the year. */
    WEIGHTED_AVERAGE,
    ;

    /**
     * The days whose balances are averaged, for a year from [start] to [end]: the twelve months
     * up to its end, or fewer for a society's short first year.
     */
    fun balanceDates(
        start: LocalDate,
        end: LocalDate,
    ): List<LocalDate> =
        when (this) {
            YEAR_END_BALANCE -> {
                listOf(end)
            }

            WEIGHTED_AVERAGE -> {
                (LAST_MONTH downTo 0L).map { end.monthsBefore(it) }.filter { it >= start }
            }
        }

    private fun LocalDate.monthsBefore(months: Long): LocalDate =
        if (dayOfMonth == lengthOfMonth()) {
            YearMonth.from(this).minusMonths(months).atEndOfMonth()
        } else {
            minusMonths(months)
        }

    private companion object {
        const val LAST_MONTH = 11L
    }
}

/** Where the money of a declared year comes from (ADR 0068 N6, O2). */
enum class InterestSource {
    /** A cost of the year itself, declared before the year closes. */
    EXPENSE,

    /** What the general meeting set aside out of the surplus of the closed year. */
    SURPLUS,
}

/** The arithmetic of a declared year. */
object YearlyInterest {
    private const val AMOUNT_SCALE = 6
    private val PERCENT = BigDecimal(100)

    /** The average of balances that add up to [sum] over [dates] days, as it is stored. */
    fun average(
        sum: BigDecimal,
        dates: Int,
    ): BigDecimal = sum.divide(BigDecimal(dates), AMOUNT_SCALE, RoundingMode.DOWN)

    /**
     * What [ratePercent] of the average of balances that add up to [sum] over [dates] days gives,
     * rounded down to the minor unit of [currencyCode] and only once.
     */
    fun gross(
        sum: BigDecimal,
        dates: Int,
        ratePercent: BigDecimal,
        currencyCode: String,
    ): BigDecimal {
        val scale = Currency.getInstance(currencyCode).defaultFractionDigits
        return (sum * ratePercent).divide(PERCENT * BigDecimal(dates), scale, RoundingMode.DOWN)
    }
}
