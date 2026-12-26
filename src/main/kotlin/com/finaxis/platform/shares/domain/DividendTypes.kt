package com.finaxis.platform.shares.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.util.Currency

/** What a dividend is worked out on; `V106`'s `chk_dividend_declaration_basis`. */
enum class DividendBasis {
    /** What was paid on the shares when the year ended. */
    YEAR_END_BALANCE,

    /** The average of the twelve month-end balances of the year. */
    WEIGHTED_AVERAGE,

    ;

    /** The days whose balances the basis averages, for a year that ended on [yearEnd]. */
    fun balanceDates(yearEnd: LocalDate): List<LocalDate> =
        when (this) {
            YEAR_END_BALANCE -> listOf(yearEnd)
            WEIGHTED_AVERAGE -> (LAST_MONTH downTo 0L).map { yearEnd.monthsBefore(it) }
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

/** Who earns a dividend (ADR 0064 S21); `V106`'s `chk_dividend_declaration_eligibility`. */
enum class DividendEligibility {
    /** Those who still held shares when the year ended. */
    HOLDER_AT_YEAR_END,

    /** Those who held shares on any day the basis looks at, though they left since. */
    HELD_DURING_YEAR,
}

/** The states of a declaration; `V106`'s `chk_dividend_declaration_status`. */
enum class DividendDeclarationStatus {
    /** Being prepared: its rates may change and it may be computed again. */
    DRAFT,

    /** Submitted, awaiting a decision. */
    PENDING_APPROVAL,

    /** Approved, being posted. */
    APPROVED,

    /** Posted to the ledger. */
    POSTED,

    /** Given up as a draft. */
    CANCELLED,

    /** Posted, then taken back whole. */
    REVERSED,
}

/** The states of what one account earns; `V106`'s `chk_dividend_allocation_status`. */
enum class DividendAllocationStatus {
    /** Worked out; nothing is posted. */
    COMPUTED,

    /** Payable to the member. */
    POSTED,

    /** Sent to where the member wants it. */
    ROUTED,

    /** Posted, then taken back with the whole dividend. */
    REVERSED,
}

/** Where a member's dividend goes; `V102`'s `chk_share_account_payout_route`. */
enum class DividendPayoutRoute {
    /** Into the member's savings. */
    SAVINGS,

    /** Paid in cash or to a bank. */
    CASH,

    /** Into more shares of the account that earned it. */
    REINVEST,

    /** Kept as what the society owes the member. */
    PAYABLE,
}

/** What becomes of one account's gross: the three add up to it. */
data class DividendSplit(
    val withholdingTax: BigDecimal,
    val arrearsToShares: BigDecimal,
    val net: BigDecimal,
)

/** The arithmetic of a dividend (ADR 0064 S21). */
object DividendAmounts {
    /**
     * How [gross] divides: tax at [taxPercent], rounded half up to the minor unit, then at most
     * [arrears] towards the shares the member is behind with, and the rest is the member's.
     */
    fun split(
        gross: BigDecimal,
        taxPercent: BigDecimal,
        arrears: BigDecimal,
        currencyCode: String,
    ): DividendSplit {
        val minorUnit = Currency.getInstance(currencyCode).defaultFractionDigits
        val tax = (gross * taxPercent).divide(PERCENT, minorUnit, RoundingMode.HALF_UP)
        val toShares = arrears.min(gross - tax).max(BigDecimal.ZERO)
        return DividendSplit(tax, toShares, gross - tax - toShares)
    }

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
        val digits = Currency.getInstance(currencyCode).defaultFractionDigits
        val whole = PERCENT * BigDecimal(dates)
        return (sum * ratePercent).divide(whole, digits, RoundingMode.DOWN)
    }
}
