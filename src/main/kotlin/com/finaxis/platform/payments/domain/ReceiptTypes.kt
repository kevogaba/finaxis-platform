package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.ObligationType

/** How money came in (ADR 0067 M7). */
enum class ReceiptChannel {
    /** Notes over the counter. */
    CASH,

    /** Into an account at a bank. */
    BANK,

    /** Into the society's mobile-money float. */
    MOBILE_MONEY,

    /** A cheque, which counts once it clears. */
    CHEQUE,

    /** A member's part of an employer's payment. */
    CHECK_OFF,

    /** Money the society already held for the member; nothing came in. */
    INTERNAL,
}

/** What made a receipt. */
enum class ReceiptSource {
    /** A person recorded it. */
    CAPTURED,

    /** A line of an imported statement. */
    STATEMENT,

    /** An employer's remittance. */
    REMITTANCE,
}

/** What became of the money of a receipt. */
enum class ReceiptStatus {
    /** A cheque that has not cleared. */
    UNCLEARED,

    /** All of it was applied or is held for the member. */
    ALLOCATED,

    /** Nobody knows whose it is yet. */
    IN_SUSPENSE,

    /** An employer's payment, shared among its members. */
    SPLIT,

    /** The cheque was not honoured. */
    BOUNCED,

    /** Undone. */
    REVERSED,
}

/** Who said how a receipt was split. */
enum class ReceiptSplit {
    /** A person stated every part. */
    EXPLICIT,

    /** The by-laws' order. */
    PRIORITY,
}

/** What one part of a receipt paid. */
enum class ReceiptPartType {
    /** [ObligationType.FEE]. */
    FEE,

    /** [ObligationType.LOAN]. */
    LOAN,

    /** [ObligationType.SHARES]. */
    SHARES,

    /** [ObligationType.DEPOSIT]. */
    DEPOSIT,

    /** Nothing yet: the society holds it for the member (M6). */
    HELD,
    ;

    /** The product's own name for it, or null for held money, which payments keeps itself. */
    fun obligation(): ObligationType? = if (this == HELD) null else ObligationType.valueOf(name)

    /** Conversions. */
    companion object {
        /** The part that pays an obligation of [type]. */
        fun of(type: ObligationType): ReceiptPartType = valueOf(type.name)
    }
}

/** The life of a request to undo a receipt. */
enum class ReceiptReversalStatus {
    /** Waits for a second person. */
    PENDING,

    /** Approved, and the receipt undone. */
    APPROVED,

    /** Refused by a second person. */
    REJECTED,

    /** Taken back by who asked. */
    WITHDRAWN,
}

/** What an approved reversal did with the money. */
enum class ReceiptReversalOutcome {
    /** The receipt was a mistake: the money never came. */
    REVERSED,

    /** The money did come, for somebody else: it waits in suspense (M7). */
    TO_SUSPENSE,
}

/** How a receipt is numbered: `R` and its place in the tenant's own count. */
object ReceiptNumbers {
    private const val DIGITS = 8

    /** The number of the [sequence]th receipt. */
    fun of(sequence: Long): String = "R" + sequence.toString().padStart(DIGITS, '0')
}

/** A bank's or provider's own reference, in the one form in which two are compared. */
object PaymentReferences {
    private const val MAX_LENGTH = 100
    private val SPACES = Regex("[\\s\\u00A0]+")

    /** [text] in upper case with single spaces, or null when it is blank or too long. */
    fun normalised(text: String): String? =
        text
            .replace(SPACES, " ")
            .trim()
            .uppercase()
            .takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH }
}

/** What a settlement account of this kind receives, or null when receipts do not name it. */
fun SettlementAccountKind.receiptChannel(): ReceiptChannel? =
    when (this) {
        SettlementAccountKind.BANK -> ReceiptChannel.BANK
        SettlementAccountKind.MOBILE_MONEY_FLOAT -> ReceiptChannel.MOBILE_MONEY
        SettlementAccountKind.CHEQUE_CLEARING -> null
    }
