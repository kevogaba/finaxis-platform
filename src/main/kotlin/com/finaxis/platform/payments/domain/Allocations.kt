package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One thing a member can pay, and whose it is. */
data class OpenObligation(
    val type: ObligationType,
    val obligation: Obligation,
)

/** One part of a receipt and the obligation it pays. */
data class AllocationPart(
    val type: ObligationType,
    val reference: String,
    val branchId: UUID,
    val amount: BigDecimal,
)

/** Where a receipt's money goes: the parts in the order they are applied, and what is held. */
data class AllocationPlan(
    val parts: List<AllocationPart>,
    /** What the society keeps for the member until it is applied or paid back (ADR 0067 M6). */
    val held: BigDecimal,
)

/** A part of the split a person states. */
data class RequestedPart(
    val type: ObligationType,
    val reference: String,
    val amount: BigDecimal,
)

/** The split a person states: every part, and what they leave to be held. */
data class RequestedSplit(
    val parts: List<RequestedPart>,
    val held: BigDecimal = BigDecimal.ZERO,
)

/** Why a stated split cannot be applied exactly. */
enum class SplitProblem {
    /** A part is not a positive amount of the currency, or the held part is negative. */
    AMOUNT,

    /** The parts name an obligation twice. */
    DUPLICATE,

    /** A part names no obligation of the member. */
    UNKNOWN,

    /** A part is more than its obligation can take. */
    EXCEEDED,

    /** The parts and what is held do not add up to the receipt. */
    TOTAL,
}

/**
 * How money is split across a member's obligations (ADR 0067 M5). It is arithmetic only: the same
 * inputs always give the same plan, whose parts and held money add up to the receipt exactly.
 */
object AllocationRules {
    /**
     * Pays what is due of [open] out of [amount]: the types in the order of [priority], within a
     * type the oldest first, then by reference. What is left goes to [excess] as far as it can
     * take it, and the rest is held. A type [priority] does not name is not paid.
     */
    fun byPriority(
        amount: BigDecimal,
        open: List<OpenObligation>,
        priority: List<ObligationType>,
        excess: OpenObligation?,
    ): AllocationPlan {
        var left = amount
        val parts = mutableListOf<AllocationPart>()
        open
            .filter { it.type in priority }
            .sortedWith(dueOrder(priority))
            .forEach {
                val part = minOf(left, it.obligation.due.upTo(it.obligation.accepts))
                if (part.signum() > 0) parts += it.part(part)
                left -= part.max(BigDecimal.ZERO)
            }
        if (excess != null) {
            val index = parts.indexOfFirst { it.pays(excess) }
            val paid = parts.getOrNull(index)?.amount ?: BigDecimal.ZERO
            val more = left.upTo(excess.obligation.accepts?.minus(paid)).max(BigDecimal.ZERO)
            when {
                more.signum() == 0 -> Unit
                index < 0 -> parts += excess.part(more)
                else -> parts[index] = excess.part(paid + more)
            }
            left -= more
        }
        return AllocationPlan(parts, left)
    }

    /** The first thing wrong with [split] of [amount] across [open], or null. */
    fun problemOf(
        amount: BigDecimal,
        currencyCode: String,
        open: List<OpenObligation>,
        split: RequestedSplit,
    ): SplitProblem? {
        val byName = open.associateBy { it.type to it.obligation.reference }
        val names = split.parts.map { it.type to it.reference }
        val amounts = split.parts.map { it.amount }
        return when {
            amounts.any { it.signum() <= 0 } ||
                !(amounts + split.held).all { PaymentAmounts.fits(it, currencyCode) } -> {
                SplitProblem.AMOUNT
            }

            names.toSet().size != names.size -> {
                SplitProblem.DUPLICATE
            }

            !byName.keys.containsAll(names) -> {
                SplitProblem.UNKNOWN
            }

            split.parts.any {
                val accepts = byName.getValue(it.type to it.reference).obligation.accepts
                accepts != null && it.amount > accepts
            } -> {
                SplitProblem.EXCEEDED
            }

            amounts.fold(split.held, BigDecimal::add).compareTo(amount) != 0 -> {
                SplitProblem.TOTAL
            }

            else -> {
                null
            }
        }
    }

    /** The plan of a [split] without a problem, in the order it states. */
    fun asStated(
        open: List<OpenObligation>,
        split: RequestedSplit,
    ): AllocationPlan =
        AllocationPlan(
            split.parts.map { part ->
                open
                    .first { it.type == part.type && it.obligation.reference == part.reference }
                    .part(part.amount)
            },
            split.held,
        )

    /** Total, because a reference is one of a kind for its type. */
    private fun dueOrder(priority: List<ObligationType>): Comparator<OpenObligation> =
        compareBy(
            { priority.indexOf(it.type) },
            { it.obligation.dueSince ?: LocalDate.MAX },
            { it.obligation.reference },
        )

    private fun BigDecimal.upTo(limit: BigDecimal?): BigDecimal =
        if (limit == null) this else min(limit)

    private fun OpenObligation.part(amount: BigDecimal) =
        AllocationPart(type, obligation.reference, obligation.branchId, amount)

    private fun AllocationPart.pays(other: OpenObligation): Boolean =
        type == other.type && reference == other.obligation.reference
}
