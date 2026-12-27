package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** What the statement of a settlement account and the books do not agree on (ADR 0067 M13). */
enum class ReconciliationReason {
    /** Money came that is no receipt, such as a payout that was sent back. */
    UNEXPLAINED_IN,

    /** Money left that no payout, transfer or refund explains, such as a charge. */
    UNEXPLAINED_OUT,

    /** The line names a receipt or a payout of another amount. */
    AMOUNT_DIFFERS,

    /** A receipt, payout or transfer that no line of the statement shows. */
    NOT_ON_STATEMENT,

    /** A transfer that was sent and did not arrive on the day it should have. */
    TRANSFER_OVERDUE,

    /** The books do not hold what the statement says, once every known difference is counted. */
    BALANCE_DIFFERS,
}

/** The life of an exception. */
enum class ReconciliationStatus {
    /** Nobody explained it yet. */
    OPEN,

    /** It is settled. */
    RESOLVED,
}

/** How an exception was settled. */
enum class ReconciliationResolution {
    /** It is a receipt, payout, transfer or payment file after all. */
    MATCHED,

    /** An ordinary journal records it, or the part of it that differs. */
    JOURNAL_POSTED,

    /** What it was about was undone. */
    REVERSED,

    /** The bank or provider put it right itself. */
    PROVIDER_CORRECTED,

    /** It is known, and stays as it is. */
    ACCEPTED,
    ;

    /** Whether a person may settle an exception of [reason] so; the rest settle themselves. */
    fun settles(reason: ReconciliationReason): Boolean =
        when (reason) {
            ReconciliationReason.UNEXPLAINED_IN,
            ReconciliationReason.UNEXPLAINED_OUT,
            -> this != REVERSED

            ReconciliationReason.AMOUNT_DIFFERS -> true

            ReconciliationReason.NOT_ON_STATEMENT -> this == REVERSED || this == ACCEPTED

            ReconciliationReason.TRANSFER_OVERDUE -> false

            ReconciliationReason.BALANCE_DIFFERS -> this == ACCEPTED
        }
}

/** What a statement line can turn out to be. */
enum class ReconciledKind {
    /** Money received, or received and sent back. */
    RECEIPT,

    /** Money paid to a member, or paid and returned. */
    PAYOUT,

    /** A treasury transfer, at either end. */
    TRANSFER,

    /** A payment file whose money the bank took as one amount. */
    PAYOUT_BATCH,
}

/** One record of the books that a line is compared with. */
data class Reconciled(
    val kind: ReconciledKind,
    val id: UUID,
)

/**
 * The lines of a statement wait to be matched (#579): it was read, or somebody asked again.
 * [version] tells the requests apart. Identifiers only.
 */
data class StatementMatchingRequested(
    val organisationId: UUID,
    val statementImportId: UUID,
    val version: Long,
) : OutboxEvent
