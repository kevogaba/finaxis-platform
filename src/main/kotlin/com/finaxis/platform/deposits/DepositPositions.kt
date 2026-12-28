package com.finaxis.platform.deposits

import java.math.BigDecimal
import java.util.UUID

/** Money pledged of an account. The string form holds no amount. */
data class PledgedDeposit(
    val kind: PledgeKind,
    val obligationReference: String,
    val amount: BigDecimal,
) {
    override fun toString(): String = "PledgedDeposit(kind=$kind)"
}

/** What a member has in one account. The string form holds no amount. */
data class DepositPosition(
    val depositAccountId: UUID,
    val depositProductId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    /** Whether money may leave the account at all: it is neither frozen, dormant nor closed. */
    val open: Boolean,
    val balance: BigDecimal,
    /** The balance less everything held, legal orders included, and never below zero. */
    val available: BigDecimal,
    val pledges: List<PledgedDeposit>,
) {
    override fun toString(): String = "DepositPosition(depositAccountId=$depositAccountId)"
}

/** A member's accounts, each family apart, because lending rules count them differently. */
data class MemberDepositPositions(
    /** Non-withdrawable member deposits. */
    val bosa: List<DepositPosition>,
    /** Withdrawable savings. */
    val savings: List<DepositPosition>,
)

/**
 * What a member has with the society, for a module that asks before it lends (#590, ADR 0068 D12).
 * It writes nothing, checks no permission (the caller authorised its own act) and holds nothing:
 * [DepositHolds.place] judges again under the account's lock.
 */
interface DepositPositions {
    /** The accounts [memberId] has not closed, by number. */
    fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberDepositPositions
}
