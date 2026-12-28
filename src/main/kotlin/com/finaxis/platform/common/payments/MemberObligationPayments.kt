package com.finaxis.platform.common.payments

import java.math.BigDecimal
import java.util.UUID

/**
 * Money a product holds for a member and has put into the receipts clearing account of
 * [fromBranchId], to pay what the member owes with. [sourceId] names it for good.
 */
data class MemberObligationPayment(
    val query: ObligationQuery,
    /** Who asked for it, who was authorised to. */
    val actorId: UUID,
    /** What to pay, or null for the order the by-laws state. */
    val type: ObligationType?,
    val amount: BigDecimal,
    val currencyCode: String,
    val fromBranchId: UUID,
    val sourceId: UUID,
) {
    override fun toString(): String = "MemberObligationPayment(sourceId=$sourceId)"
}

/**
 * How a product that keeps a member's money pays what the member owes other products (#597, ADR
 * 0068 N8). `payments` implements it, so that it stays the only caller of an
 * [ObligationProvider]. Each method joins the caller's transaction, with the member locked, and
 * checks no permission. Deposits are never what is owed: money moves into those as a transfer.
 */
interface MemberObligationPayments {
    /** What the member should pay by the end of the month of [query]'s date, of [type] or all. */
    fun owed(
        query: ObligationQuery,
        type: ObligationType?,
    ): BigDecimal

    /**
     * Pays exactly the amount of [payment], or throws a refusal of the caller's whole act: when it
     * is more than is owed, or a product cannot take its part.
     */
    fun pay(payment: MemberObligationPayment)
}
