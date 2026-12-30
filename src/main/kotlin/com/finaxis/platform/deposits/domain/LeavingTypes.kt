package com.finaxis.platform.deposits.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency
import java.util.UUID

/** What a leaving member's money is doing; `V136`'s `chk_deposit_refund_status`. */
enum class RefundStatus {
    /** A payout was asked for. */
    SENT,

    /** The payout never arrived, so it is owed again. */
    OWED,
}

/** The states of an offset; `V136`'s `chk_deposit_offset_status`. */
enum class OffsetStatus {
    /** Awaiting a decision of the lender. */
    PENDING,

    /** The money paid the loan. */
    APPROVED,

    /** Refused by a second person, with a reason. */
    REJECTED,

    /** Given up by the person who asked. */
    WITHDRAWN,
}

/** The parts of a loan that an offset pays, each its own posting. */
enum class OffsetPart {
    /** What was lent. */
    PRINCIPAL,

    /** The interest due. */
    INTEREST,

    /** The fees due. */
    FEES,
}

/** What a nominee is to receive, by the id of their record. */
data class NomineeShare(
    val relatedPartyId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "NomineeShare(relatedPartyId=$relatedPartyId)"
}

/** The arithmetic of what a member gets when they leave (ADR 0068 N6, N11). */
object LeavingAmounts {
    private const val DAYS_IN_YEAR = 365
    private val PERCENT = BigDecimal(100)

    /**
     * What [ratePercent] a year gives on [balanceDays], an account's balances added up over days,
     * rounded down to the minor unit of [currencyCode] and only once.
     */
    fun interim(
        balanceDays: BigDecimal,
        ratePercent: BigDecimal,
        currencyCode: String,
    ): BigDecimal {
        val yearly = balanceDays.max(BigDecimal.ZERO) * ratePercent
        val scale = Currency.getInstance(currencyCode).defaultFractionDigits
        return yearly.divide(PERCENT * BigDecimal(DAYS_IN_YEAR), scale, RoundingMode.DOWN)
    }

    /**
     * Divides [amount] by the [percents] of the nominees, which total 100: each part is rounded
     * down, and the last takes the rest. A part of nothing is left out.
     */
    fun shareOut(
        amount: BigDecimal,
        percents: List<Pair<UUID, BigDecimal>>,
        currencyCode: String,
    ): List<NomineeShare> {
        check(isWhole(percents.map { it.second })) { "The nominees do not share the whole." }
        val scale = Currency.getInstance(currencyCode).defaultFractionDigits
        val first =
            percents.dropLast(1).map { (id, percent) ->
                NomineeShare(
                    id,
                    (amount * percent).divide(PERCENT, scale, RoundingMode.DOWN),
                )
            }
        val rest = NomineeShare(percents.last().first, amount - first.sumOf { it.amount })
        return (first + rest).filter { it.amount.signum() > 0 }
    }

    /** Whether [percents] share out the whole. */
    fun isWhole(percents: List<BigDecimal>): Boolean =
        percents.isNotEmpty() && percents.sumOf { it }.compareTo(PERCENT) == 0
}
