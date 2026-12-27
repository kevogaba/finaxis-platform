package com.finaxis.platform.payments.domain

import java.math.BigDecimal
import java.time.LocalDate

/** The life of a statement import (ADR 0067 M9). */
enum class StatementImportStatus {
    /** Stored, and waiting to be read. */
    UPLOADED,

    /** Read; its new lines wait to be matched. */
    PARSED,

    /** Something in the file could not be read, so nothing was kept. */
    REFUSED,

    /** Every line is accounted for. */
    MATCHED,
}

/** Which way the money of a statement line went, seen from the society. */
enum class StatementDirection {
    /** Received. */
    IN,

    /** Paid. */
    OUT,
}

/** What a statement line turned out to be. */
enum class StatementMatchStatus {
    /** Nothing explains it yet. */
    UNMATCHED,

    /** A receipt, payout or transfer of the society's own. */
    MATCHED,

    /** It made a receipt, because its member number was a member's. */
    CREATED_RECEIPT,

    /** An ordinary journal records it. */
    EXPLAINED,

    /** A person decided that it needs nothing. */
    IGNORED,
}

/** Why a file that is read is refused. A finding names one, and never what the file says. */
enum class StatementFindingCode {
    /** The file is not text of the stated encoding, or not of its format. */
    FILE_UNREADABLE,

    /** The file has more lines than one import takes. */
    TOO_MANY_LINES,

    /** The header line lacks a column of the layout, or has it twice. */
    COLUMN_MISSING,

    /** The line has fewer cells than the layout needs. */
    LINE_TOO_SHORT,

    /** A date is missing or is not one. */
    DATE_INVALID,

    /** An amount is missing, is not one, or is on both sides; at line 0, the closing balance. */
    AMOUNT_INVALID,

    /** Nothing says whether the money came in or went out. */
    DIRECTION_INVALID,

    /** The provider's reference is longer than 100 characters. */
    REFERENCE_TOO_LONG,

    /** The line is in another currency than the account. */
    CURRENCY_OTHER,

    /** The file holds statements of more than one account. */
    ACCOUNTS_MIXED,

    /** The line was booked outside the period stated with the file. */
    OUTSIDE_PERIOD,

    /** A payroll number is missing or is not one. */
    PAYROLL_NUMBER_INVALID,

    /** An employer's file says that nothing was deducted from anybody. */
    NOTHING_DEDUCTED,
}

/** One thing wrong with a file; [line] is 0 for the file as a whole. */
data class StatementFinding(
    val line: Int,
    val code: StatementFindingCode,
)

/** Raised by a reader that cannot go on: the [finding] is all there is to say. */
class UnreadableStatementException(
    val finding: StatementFinding,
) : RuntimeException("Unreadable statement: ${finding.code} at line ${finding.line}")

/**
 * The text of a statement line that may name a person. It is stored sealed, and its string form
 * says nothing.
 */
data class StatementText(
    val details: String? = null,
    val counterparty: String? = null,
    val memberNumber: String? = null,
) {
    /** This text, or null when there is nothing to keep. */
    fun orNull(): StatementText? = takeUnless { it == StatementText() }

    override fun toString(): String = "StatementText([redacted])"
}

/** What two lines must share to be the same one, but for their occurrence. */
data class StatementLineKey(
    val bookedOn: LocalDate,
    val direction: StatementDirection,
    val amount: BigDecimal,
    val reference: String?,
)

/**
 * One transaction of a statement. [line] is where it stands in the file, and [occurrence] which of
 * the file's equal lines it is, counted from 1.
 */
data class StatementEntry(
    val line: Int,
    val key: StatementLineKey,
    val valueDate: LocalDate,
    val text: StatementText,
    val occurrence: Int = 1,
)

/** What a reader made of a file: its transactions, or what is wrong with it. */
data class StatementReading(
    val entries: List<StatementEntry>,
    val closingBalance: BigDecimal?,
    val findings: List<StatementFinding>,
)
