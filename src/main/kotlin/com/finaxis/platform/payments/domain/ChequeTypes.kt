package com.finaxis.platform.payments.domain

/** Which way the money of a cheque goes (#580, ADR 0067 M12). */
enum class ChequeDirection {
    /** A member paid with it. */
    IN,

    /** The society drew it for a payout. */
    OUT,
}

/** Where a cheque is on its way. */
enum class ChequeStatus {
    /** Paid in and not cleared: its money pays nothing yet. */
    RECEIVED,

    /** The bank has the money. */
    CLEARED,

    /** The bank did not honour it. */
    BOUNCED,

    /** Handed to the member. */
    ISSUED,

    /** The bank paid it. */
    PRESENTED,

    /** Stopped before the bank paid it. */
    CANCELLED,
}

/** Why a cheque did not clear. */
enum class ChequeBounceReason {
    /** The drawer's account held too little. */
    INSUFFICIENT_FUNDS,

    /** The drawer's account is closed. */
    ACCOUNT_CLOSED,

    /** The drawer stopped it. */
    PAYMENT_STOPPED,

    /** A date, a signature or an amount on it is wrong. */
    NOT_IN_ORDER,

    /** The society recorded it wrongly; the member owes no fee. */
    RECORDED_IN_ERROR,

    /** Any other reason the bank gave. */
    OTHER,
}

/** The forms in which the numbers of cheques and the codes of banks are kept and compared. */
object ChequeNumbers {
    private val FORM = Regex("[0-9A-Z]{1,20}")

    /** [text] as it is kept, in capitals and without spaces, or null when it cannot be one. */
    fun normalised(text: String): String? = compact(text).takeIf { FORM.matches(it) }

    /** [text] without leading zeros, which banks print or leave out; null when nothing is left. */
    fun significant(text: String): String? =
        compact(text).trimStart('0').takeIf { FORM.matches(it) }

    private fun compact(text: String) = text.filterNot(Char::isWhitespace).uppercase()
}
