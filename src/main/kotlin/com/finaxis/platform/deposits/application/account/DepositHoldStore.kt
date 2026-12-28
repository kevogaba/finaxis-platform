package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.domain.DepositHoldKind
import com.finaxis.platform.deposits.domain.DepositHoldStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** Money of an account that may not leave it. The string form holds no amount or reference. */
data class DepositHold(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val kind: DepositHoldKind,
    val amount: BigDecimal,
    val obligationReference: String,
    val status: DepositHoldStatus,
    val createdAt: Instant,
    val createdBy: UUID?,
    val endedAt: Instant?,
    val endedBy: UUID?,
) {
    override fun toString(): String = "DepositHold(id=$id, kind=$kind, status=$status)"
}

/**
 * Persistence port of `deposit_hold` (`V128`), scoped to one tenant. The caller of a write holds
 * the account, whose version moves with it: a transaction that read the account before then starts
 * again, rather than pay out what is now held.
 */
@Suppress("TooManyFunctions") // One method per step of a hold.
interface DepositHoldStore {
    /** The member who owns the account [accountId], or null when the tenant has none. */
    fun ownerOf(
        organisationId: UUID,
        accountId: UUID,
    ): UUID?

    /** The account [accountId] of either family, locked with its balance, or null. */
    fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): DepositAccount?

    /** Holds [amount] of the locked [account], or answers null when the reference is in use. */
    fun place(
        account: DepositAccount,
        kind: DepositHoldKind,
        obligationReference: String,
        amount: BigDecimal,
        actorId: UUID,
    ): DepositHold?

    /** The `ACTIVE` pledge [obligationReference] of [kind], which is no legal order, or null. */
    fun activePledge(
        organisationId: UUID,
        kind: DepositHoldKind,
        obligationReference: String,
    ): DepositHold?

    /** The `ACTIVE` pledges of the accounts of [memberId], the oldest first. */
    fun pledgesOf(
        organisationId: UUID,
        memberId: UUID,
    ): List<DepositHold>

    /** The hold [holdId] of [account], or null. */
    fun find(
        account: DepositAccount,
        holdId: UUID,
    ): DepositHold?

    /** Lowers the `ACTIVE` [hold] of the locked [account] to [remaining], which is above zero. */
    fun lower(
        account: DepositAccount,
        hold: DepositHold,
        remaining: BigDecimal,
        actorId: UUID,
    )

    /** Ends the `ACTIVE` [hold] of the locked [account]. */
    fun end(
        account: DepositAccount,
        hold: DepositHold,
        status: DepositHoldStatus,
        actorId: UUID,
    )

    /** A page of the holds of [account], those in force first, then newest first. */
    fun page(
        account: DepositAccount,
        page: Int,
        size: Int,
    ): DepositPage<DepositHold>
}
