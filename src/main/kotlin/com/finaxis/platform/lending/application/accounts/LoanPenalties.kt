package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.domain.ChargeBasis
import com.finaxis.platform.lending.domain.LoanAmounts
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanReferences
import com.finaxis.platform.lending.domain.PenaltyBase
import com.finaxis.platform.lending.domain.PenaltyRule
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** Something that a loan came to owe by itself, because a day came. */
interface FallenDue {
    /** What it posts. */
    val event: LoanPostingEvent

    /** What it adds to the debt. */
    val parts: LoanParts

    /** Names it for good among the movements of its loan. */
    val reference: String
}

/** What the instalment that was due on [dueOn] costs for being late on [on]. */
data class LoanPenalty(
    val dueOn: LocalDate,
    val on: LocalDate,
    val amount: BigDecimal,
) : FallenDue {
    override val event = LoanPostingEvent.LOAN_PENALTY

    override val parts get() = LoanParts(penalty = amount)

    override val reference get() = LoanReferences.penalty(dueOn, on)

    override fun toString(): String = "LoanPenalty(dueOn=$dueOn, on=$on)"
}

/** What the penalties of a loan are worked out from. */
data class PenaltyBasis(
    val schedule: List<LoanInstalment>,
    val rule: PenaltyRule,
    /** The penalties that each instalment already cost, by its due date. */
    val charged: Map<LocalDate, BigDecimal>,
    /** Since when the law limits what the loan may cost, and to what; null for no limit. */
    val limit: LoanDelinquency?,
) {
    override fun toString(): String = "PenaltyBasis(instalments=${schedule.size})"
}

/**
 * This with [penalties] that are only now worked out: those of the days until the loan became
 * delinquent were owed then, whenever the run that finds them comes, and the others count since.
 */
fun LoanDelinquency.with(penalties: List<LoanPenalty>): LoanDelinquency {
    val (then, later) = penalties.partition { it.on <= since }
    return copy(
        owedThen = owedThen + then.sumOf { it.amount },
        chargedSince = chargedSince + later.sumOf { it.amount },
    )
}

/**
 * The one formula of the penalties of a loan (ADR 0069 N8). An instalment that is still late when
 * its days of grace are over costs one, and another each month after that if the product says so.
 * Every act on a loan first brings it up to today, so what is late now was late on every day that
 * is still to be looked at. Pure.
 */
object LoanPenalties {
    private val HUNDRED = BigDecimal(100)

    /** What [loan] costs for the days since it was last looked at, up to and with [today]. */
    fun of(
        loan: LoanAccount,
        basis: PenaltyBasis,
        today: LocalDate,
    ): List<LoanPenalty> {
        val seen = loan.position.earnings.penalisedTo ?: loan.terms.disbursedOn
        val scale = LoanAmounts.decimalsOf(loan.currencyCode)
        val each =
            lateOf(loan, basis.schedule, today).flatMap { (line, late) ->
                val amount = amountOf(basis.rule, late, scale)
                val days =
                    daysOf(basis.rule, line.dueOn)
                        .takeWhile { it <= today }
                        .filter { it > seen }
                        .toList()
                val charged = basis.charged[line.dueOn] ?: BigDecimal.ZERO
                within(basis.rule.maximum?.minus(charged), days.map { it to amount })
                    .map { (on, part) -> LoanPenalty(line.dueOn, on, part) }
            }
        val inOrder = each.sortedBy { it.on }
        val limit = basis.limit ?: return inOrder
        val (then, later) = inOrder.partition { it.on <= limit.since }
        val left = limit.with(then).left.setScale(scale, RoundingMode.DOWN)
        return then +
            within(left, later.map { it to it.amount })
                .map { (penalty, part) -> penalty.copy(amount = part) }
    }

    /** What is late of an instalment, and of that the principal. */
    private data class Late(
        val whole: BigDecimal,
        val principal: BigDecimal,
    )

    /** The instalments of which something is late on [today], in order. */
    private fun lateOf(
        loan: LoanAccount,
        schedule: List<LoanInstalment>,
        today: LocalDate,
    ): List<Pair<LoanInstalment, Late>> {
        val due = LoanDues.on(loan, schedule, today)
        val since = due.pastDueSince ?: return emptyList()
        val position = loan.position
        val owed = due.parts.principal + due.parts.interest
        var asked = BigDecimal.ZERO
        var principalAsked = BigDecimal.ZERO
        val unpaid =
            schedule.filter { it.dueOn <= today }.map { line ->
                asked += line.principalAndInterest
                principalAsked += line.principalDue
                val whole = unpaid(asked - position.scheduledPaid, line.principalAndInterest)
                val principal =
                    unpaid(principalAsked - position.scheduledPrincipalPaid, line.principalDue)
                line to Late(whole, minOf(principal, whole, position.owed.principal))
            }
        return withoutUnearned(unpaid, owed)
            .filter { (line, late) -> line.dueOn in since..<today && late.whole.signum() > 0 }
    }

    /**
     * [unpaid] with no more interest in it than was earned, so that together it is what is [owed]:
     * the interest that is missing is that of the latest instalments.
     */
    private fun withoutUnearned(
        unpaid: List<Pair<LoanInstalment, Late>>,
        owed: BigDecimal,
    ): List<Pair<LoanInstalment, Late>> {
        var unearned = (unpaid.sumOf { (_, late) -> late.whole } - owed).max(BigDecimal.ZERO)
        return unpaid
            .asReversed()
            .map { (line, late) ->
                val cut = unearned.min(late.whole - late.principal)
                unearned -= cut
                line to late.copy(whole = late.whole - cut)
            }.asReversed()
    }

    private fun unpaid(
        left: BigDecimal,
        ofLine: BigDecimal,
    ): BigDecimal = left.max(BigDecimal.ZERO).min(ofLine)

    private fun amountOf(
        rule: PenaltyRule,
        late: Late,
        scale: Int,
    ): BigDecimal {
        if (rule.basis == ChargeBasis.FLAT) return rule.value.setScale(scale)
        val base = if (rule.base == PenaltyBase.PRINCIPAL) late.principal else late.whole
        return (base * rule.value).divide(HUNDRED, scale, RoundingMode.HALF_EVEN)
    }

    /** The days on which an instalment that was due on [dueOn] costs a penalty while it is late. */
    private fun daysOf(
        rule: PenaltyRule,
        dueOn: LocalDate,
    ): Sequence<LocalDate> {
        val first = dueOn.plusDays(rule.graceDays + 1L)
        if (!rule.monthly) return sequenceOf(first)
        return generateSequence(0L) { it + 1 }.map(first::plusMonths)
    }

    /** As much of [amounts], the first ones first, as [most] leaves room for. */
    private fun <T> within(
        most: BigDecimal?,
        amounts: List<Pair<T, BigDecimal>>,
    ): List<Pair<T, BigDecimal>> {
        var left = most ?: return amounts.filter { (_, amount) -> amount.signum() > 0 }
        return amounts
            .map { (what, amount) ->
                val part = amount.min(left).max(BigDecimal.ZERO)
                left -= part
                what to part
            }.filter { (_, part) -> part.signum() > 0 }
    }
}
