package com.finaxis.platform.shares.application.account

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What of a member's shares is unfinished, over all their accounts. */
data class UnfinishedShares(
    /** An account still holds shares. */
    val held: Boolean,
    /** A transfer, an offset or a reversal of an account waits for a decision. */
    val requested: Boolean,
    /** The opening batch that has not posted states shares for an account. */
    val opening: Boolean,
)

/** What a member's exit asks of their accounts (ADR 0064 S1); every statement is one tenant's. */
interface ShareExitStore {
    /** What is unfinished for [memberId]; [batchId] is the tenant's unposted opening batch. */
    fun unfinished(
        organisationId: UUID,
        memberId: UUID,
        batchId: UUID?,
    ): UnfinishedShares

    /** Closes the open accounts of [memberId] that hold nothing, and returns them by number. */
    fun closeEmpty(
        organisationId: UUID,
        memberId: UUID,
        closedOn: LocalDate,
        actorId: UUID,
    ): List<ShareAccount>

    /** What transfers recorded from [since] on took out of [account], but for reversed ones. */
    fun transferredOutSince(
        account: ShareAccount,
        since: Instant,
    ): BigDecimal
}
