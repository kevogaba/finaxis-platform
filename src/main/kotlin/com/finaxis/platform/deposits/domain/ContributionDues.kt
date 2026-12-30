package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/** An amount asked for each month from [from] on, until the next one of its list. */
data class MonthlyAmount(
    val from: LocalDate,
    val amount: BigDecimal,
) {
    override fun toString(): String = "MonthlyAmount(from=$from)"
}

/** What decides what a member owes their non-withdrawable deposits, each list in date order. */
data class ContributionTerms(
    /** The first month the by-laws ask the member for. */
    val firstMonth: YearMonth,
    /** What the member agreed to; the last one of a day counts. */
    val agreed: List<MonthlyAmount>,
    /** The least the by-laws ask, whatever the member agreed to. */
    val leastAsked: List<MonthlyAmount>,
) {
    override fun toString(): String = "ContributionTerms(firstMonth=$firstMonth)"
}

/** What is owed on a date; [due] is from earlier months and [expected] adds the month's own. */
data class ContributionDues(
    val due: BigDecimal,
    val expected: BigDecimal,
    /** The first day of the oldest month not paid in full, when anything is [due]. */
    val dueSince: LocalDate?,
) {
    override fun toString(): String = "ContributionDues(dueSince=$dueSince)"
}

/**
 * What a member owes their monthly deposits (ADR 0068 N4): the sum of the months' amounts less all
 * that was [paid]. Nothing is stored, so paying ahead counts and catching up clears it at once. A
 * month asks what applied on its first day: a later change never rewrites it.
 */
fun ContributionTerms.duesOn(
    date: LocalDate,
    paid: BigDecimal,
): ContributionDues {
    val month = YearMonth.from(date)
    val first = minOf(firstMonth, agreed.firstOrNull()?.let { YearMonth.from(it.from) } ?: month)
    var asked = BigDecimal.ZERO
    var before = BigDecimal.ZERO
    var oldest: YearMonth? = null
    generateSequence(first) { it.plusMonths(1) }.takeWhile { it <= month }.forEach {
        before = asked
        asked += amountOf(it)
        if (oldest == null && asked > paid) oldest = it
    }
    val due = (before - paid).max(BigDecimal.ZERO)
    return ContributionDues(
        due = due,
        expected = (asked - paid).max(BigDecimal.ZERO),
        dueSince = oldest?.atDay(1)?.takeIf { due.signum() > 0 },
    )
}

/** The amount agreed to, or the least the by-laws ask where that is more. */
private fun ContributionTerms.amountOf(month: YearMonth): BigDecimal {
    val least = if (month >= firstMonth) leastAsked.on(month) else BigDecimal.ZERO
    return agreed.on(month).max(least)
}

private fun List<MonthlyAmount>.on(month: YearMonth): BigDecimal =
    lastOrNull { it.from <= month.atDay(1) }?.amount ?: BigDecimal.ZERO
