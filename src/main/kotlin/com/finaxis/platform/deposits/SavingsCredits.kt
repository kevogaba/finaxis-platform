package com.finaxis.platform.deposits

import java.math.BigDecimal
import java.util.UUID

/**
 * Money that another module owes a member and that goes into their savings. That module has already
 * credited it to what is payable to members, in [fromBranchId], with the journal
 * [sourceJournalId]. [toString] shows no amount.
 */
data class SavingsCredit(
    val organisationId: UUID,
    /** Who authorised it. */
    val actorId: UUID,
    val memberId: UUID,
    val fromBranchId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val sourceJournalId: UUID,
    /** The record of the other module that it settles, once. */
    val sourceId: UUID,
) {
    override fun toString(): String = "SavingsCredit(sourceId=$sourceId)"
}

/** The savings account that took the money. */
data class CreditedSavings(
    val depositAccountId: UUID,
)

/**
 * How a loan is paid into the member's savings (#610, ADR 0069 N13): their oldest open ordinary
 * account, as a dividend's is. It runs in the caller's posting transaction, with the member locked,
 * and trusts its caller: it checks no permission.
 */
fun interface SavingsCredits {
    /**
     * Pays [credit] in, or answers null, having written nothing, when the member has no such
     * account or is leaving, or when the savings product does not take the money from the very
     * account it was credited to.
     */
    fun credit(credit: SavingsCredit): CreditedSavings?
}
