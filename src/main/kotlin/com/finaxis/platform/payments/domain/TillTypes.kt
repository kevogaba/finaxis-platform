package com.finaxis.platform.payments.domain

import java.math.BigDecimal

/** What holds cash (ADR 0067 M10). */
enum class TillKind {
    /** A teller's till; it closes each day empty. */
    TILL,

    /** The cash store of a branch, which keeps its cash overnight. */
    VAULT,
}

/** The life of a till; only an `ACTIVE` one holds cash. */
enum class TillStatus {
    /** In use. */
    ACTIVE,

    /** No longer used, for good. */
    CLOSED,
}

/** The day of one person at one till. */
enum class TillSessionStatus {
    /** Cash may move in and out. */
    OPEN,

    /** The cash was counted; a teller's till then only gives it away. */
    BALANCING,

    /** The day is done. */
    CLOSED,
}

/** Where a session's excess or shortage stands. */
enum class TillVarianceStatus {
    /** Waits for a person other than the teller. */
    PENDING,

    /** Approved and posted. */
    APPROVED,
}

/** Why the cash of a till changed; [inward] is null where either sign is possible. */
enum class TillMovementType(
    val inward: Boolean?,
) {
    /** A member paid in cash. */
    RECEIPT(true),

    /** A member was paid cash. */
    PAYOUT(false),

    /** Cash arrived from another till, the vault or a bank. */
    TRANSFER_IN(true),

    /** Cash left for another till, the vault or a bank. */
    TRANSFER_OUT(false),

    /** More was counted than expected. */
    OVER(true),

    /** Less was counted than expected. */
    SHORT(false),

    /** What the till held when the society went live. */
    OPENING(true),

    /** Undoes an earlier movement. */
    REVERSAL(null),
}

/** The life of a cash transfer (ADR 0067 M10). */
enum class CashTransferStatus {
    /** Waits for a second person. */
    PENDING,

    /** May be received; nothing is posted yet. */
    APPROVED,

    /** On its way from or to a bank or float. */
    SENT,

    /** Arrived and posted. */
    RECEIVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by its requester before a decision. */
    WITHDRAWN,

    /** Called off after its approval. */
    CANCELLED,
}

/** [count] notes or coins of [value]. */
data class CashCount(
    val value: BigDecimal,
    val count: Int,
)

/** How cash is counted. */
object CashCounting {
    private const val MAX_KINDS = 50
    private const val MAX_COUNT = 1_000_000

    /** What [counts] add up to; no counts at all is an empty till. */
    fun total(counts: List<CashCount>): BigDecimal =
        counts.fold(BigDecimal.ZERO) { sum, line -> sum + line.value * line.count.toBigDecimal() }

    /**
     * Whether [counts] name each value once, count at least one of each and are in [denominations],
     * or, where the tenant states none, in amounts [currencyCode] can hold.
     */
    fun isValid(
        counts: List<CashCount>,
        denominations: List<BigDecimal>,
        currencyCode: String,
    ): Boolean =
        counts.size <= MAX_KINDS &&
            counts.map { it.value.stripTrailingZeros() }.toSet().size == counts.size &&
            counts.all {
                it.value.signum() > 0 &&
                    it.count in 1..MAX_COUNT &&
                    PaymentAmounts.fits(it.value, currencyCode) &&
                    (
                        denominations.isEmpty() ||
                            denominations.any { known -> known.compareTo(it.value) == 0 }
                    )
            } &&
            PaymentAmounts.fits(total(counts), currencyCode)
}
