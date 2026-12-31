package com.finaxis.platform.deposits

import java.math.BigDecimal
import java.util.UUID

/** What a pledge of a member's deposits secures. */
enum class PledgeKind {
    /** The member's own loan. */
    LOAN_COLLATERAL,

    /** The loan of someone the member guarantees. */
    GUARANTEE_LIEN,
}

/** Money of one account to pledge. The string form holds no amount. */
data class DepositPledge(
    val depositAccountId: UUID,
    val kind: PledgeKind,
    /**
     * The lender's opaque id of what is secured, 1 to 200 characters and never a person's name.
     * While it is pledged for, the same kind and reference pledge nothing else in the tenant.
     */
    val obligationReference: String,
    /** Positive, in the account's currency. */
    val amount: BigDecimal,
) {
    override fun toString(): String = "DepositPledge(kind=$kind)"
}

/**
 * Pledges members' deposits for the module that lends (#590, ADR 0068 D7, N9). It decides who may
 * pledge what for whom; this one makes the money unavailable. Every call joins the caller's
 * transaction, checks no permission and is audited in the name of `actorId`.
 */
interface DepositHolds {
    /**
     * Places every one of [pledges], or none, and answers their ids in the same order. All of one
     * loan's go in one call: the members and the accounts are locked in one order (N15), so the
     * caller holds no lock of another member yet. Refuses a pledge of more than the account has
     * available, a member who is leaving, an account that is not open and a reference in use.
     */
    fun place(
        organisationId: UUID,
        actorId: UUID,
        pledges: List<DepositPledge>,
    ): List<UUID>

    /**
     * Locks the accounts [depositAccountIds] in the one order (N15). Whoever changes pledges of
     * more than one account in one transaction calls it first.
     */
    fun lockAccounts(
        organisationId: UUID,
        depositAccountIds: Set<UUID>,
    )

    /**
     * Lowers the pledge [obligationReference] of [kind] to [remaining] as the loan is repaid; zero
     * ends it. It is never raised: a larger pledge is a new one.
     */
    fun lower(
        organisationId: UUID,
        actorId: UUID,
        kind: PledgeKind,
        obligationReference: String,
        remaining: BigDecimal,
    )
}
