package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.shares.domain.DividendPayoutRoute
import java.math.BigDecimal
import java.util.UUID

/** What is still owed to one member out of a posted dividend, and where they want it. */
data class DividendToPay(
    val allocationId: UUID,
    val memberId: UUID,
    val shareAccountId: UUID,
    val shareProductId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    /** The journal that made the dividend payable. */
    val journalEntryId: UUID,
    /** What pays for the shares the member was behind with; zero once it did. */
    val arrearsToShares: BigDecimal,
    /** The compulsory product it buys, null for the one the society asks its members to pay. */
    val arrearsProductId: UUID?,
    val net: BigDecimal,
    /** The member's choice, null for the by-laws' default. */
    val chosenRoute: DividendPayoutRoute?,
    val rowVersion: Long,
) {
    override fun toString(): String = "DividendToPay(allocationId=$allocationId)"
}

/**
 * Shares of the product [shareProductId] to buy with what [journalEntryId] made payable; without
 * one, of the compulsory product the society asks its members to pay.
 */
data class DividendPurchase(
    val journalEntryId: UUID,
    val shareProductId: UUID?,
)

/** Persistence port of the payout of `dividend_allocation`; only the counting run is touched. */
interface DividendPayoutStore {
    /**
     * What of [declaration] is still owed after the allocation [after] (null for the first), at
     * most [limit] in id order: what was never paid out, and the rest of what paid for unpaid
     * shares only.
     */
    fun owed(
        declaration: DividendDeclaration,
        after: UUID?,
        limit: Int,
    ): List<DividendToPay>

    /** What the allocation [id] is owed, or null when that was paid out meanwhile. */
    fun owed(
        declaration: DividendDeclaration,
        id: UUID,
    ): DividendToPay?

    /**
     * The shares that what [declaration] still owes is to buy, when [default] is where the by-laws
     * send it.
     */
    fun purchases(
        declaration: DividendDeclaration,
        default: DividendPayoutRoute,
    ): Set<DividendPurchase>

    /**
     * Marks the allocation [id] paid out by [route], which is `PAYABLE` when only its unpaid shares
     * were paid. One of which nothing was paid is never marked, so that a dividend nobody was
     * paid out of can still be reversed (S21).
     */
    fun routed(
        declaration: DividendDeclaration,
        id: UUID,
        route: DividendPayoutRoute,
        actorId: UUID,
    )
}

/** The port that takes back a dividend that was sent to a member and never reached them. */
fun interface DividendReturnStore {
    /** Leaves the allocation [allocationId], paid by [from], payable to the member once more. */
    fun returned(
        organisationId: UUID,
        allocationId: UUID,
        from: DividendPayoutRoute,
        actorId: UUID,
    )
}

/** The port that writes where the dividends of an account go. */
fun interface DividendRouteStore {
    /** Sets [route] on the account, null for the by-laws' default; false when it is not open. */
    fun choose(
        organisationId: UUID,
        shareAccountId: UUID,
        route: DividendPayoutRoute?,
        actorId: UUID,
    ): Boolean
}
