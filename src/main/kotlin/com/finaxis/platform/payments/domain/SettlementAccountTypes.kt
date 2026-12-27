package com.finaxis.platform.payments.domain

/** What a settlement account is (ADR 0067 M2). */
enum class SettlementAccountKind {
    /** An account at a bank. */
    BANK,

    /** The society's balance at a mobile-money provider. */
    MOBILE_MONEY_FLOAT,

    /** Cheques received and not yet cleared. */
    CHEQUE_CLEARING,
}

/** The life of a settlement account; only an `APPROVED` one takes money. */
enum class SettlementAccountStatus {
    /** Waits for a second person. */
    PENDING,

    /** In use. */
    APPROVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by its proposer. */
    WITHDRAWN,

    /** No longer used, for good. */
    CLOSED,
}

/** The society's own account number, which only a mask ever shows. */
object SettlementAccountNumbers {
    private const val SHOWN = 4
    private val FORM = Regex("[A-Za-z0-9](?:[A-Za-z0-9 /-]{2,32})[A-Za-z0-9]")

    /** Whether [number] is 4 to 34 letters, digits and separators. */
    fun isValid(number: String): Boolean = FORM.matches(number)

    /** [number] with its last four characters shown, or fewer so that half stays hidden. */
    fun mask(number: String): String {
        val shown = minOf(SHOWN, number.length / 2)
        return "*".repeat(number.length - shown) + number.takeLast(shown)
    }
}
