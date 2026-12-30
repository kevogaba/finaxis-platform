package com.finaxis.platform.deposits.domain

import java.util.UUID

/** The source references that deposits gives its own movements; no payment may use one. */
object DepositReferences {
    /** What the reference of an undoing starts with, before the movement's id. */
    const val REVERSAL = "reversal:"

    private const val TRANSFER = "transfer:"
    private const val OPENING = "opening:"
    private const val INTEREST = "interest:"

    /** Whether [reference] looks like one of these. */
    fun isReserved(reference: String): Boolean =
        listOf(REVERSAL, TRANSFER, OPENING, INTEREST).any(reference::startsWith)

    /** The undoing of the movement [movementId]. */
    fun reversalOf(movementId: UUID): String = "$REVERSAL$movementId"

    /** Both sides of the transfer [transferId]. */
    fun transfer(transferId: UUID): String = "$TRANSFER$transferId"

    /** Every account the opening batch [batchId] brought in. */
    fun opening(batchId: UUID): String = "$OPENING$batchId"

    /** Every account that was paid its interest after the run [runId]. */
    fun interest(runId: UUID): String = "$INTEREST$runId"
}
