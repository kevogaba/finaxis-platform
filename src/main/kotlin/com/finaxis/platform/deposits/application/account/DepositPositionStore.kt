package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.domain.DepositMovementType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One movement of an account; [amount] is signed. */
data class DepositMovement(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val type: DepositMovementType,
    val amount: BigDecimal,
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val reversesMovementId: UUID?,
    val reversedByMovementId: UUID?,
    val createdAt: Instant,
    val createdBy: UUID?,
) {
    override fun toString(): String = "DepositMovement(id=$id, type=$type)"
}

/** A movement to apply to a locked account. */
data class NewDepositMovement(
    val type: DepositMovementType,
    val amount: BigDecimal,
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val actorId: UUID,
    val reversesMovementId: UUID? = null,
) {
    override fun toString(): String = "NewDepositMovement(type=$type)"
}

/**
 * The write port of the deposit sub-ledger (`V127`). **Only [DepositMovementService] and
 * [DepositRemovals] may use it** (`DepositLedgerRuleTests`), so no balance moves without a movement
 * and a journal. Every method is scoped to one tenant and joins the caller's transaction.
 */
interface DepositPositionStore {
    /** The account [accountId] of either family, locked with its balance, or null. */
    fun lockAccount(
        organisationId: UUID,
        accountId: UUID,
    ): DepositAccount?

    /** The member's first account of the product, locked with its balance, or null. */
    fun lockAccountOf(
        organisationId: UUID,
        memberId: UUID,
        productId: UUID,
    ): DepositAccount?

    /** The movement [sourceReference] made on the account, or null. */
    fun movementBySource(
        account: DepositAccount,
        sourceReference: String,
    ): DepositMovement?

    /**
     * The movement journal [journalEntryId] posted that can be undone, money received or paid out,
     * or null.
     */
    fun undoableBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): DepositMovement?

    /** The member who owns the account [accountId]. */
    fun memberOf(
        organisationId: UUID,
        accountId: UUID,
    ): UUID

    /** Records [movement] on the locked [account] and moves its balance with it. */
    fun apply(
        account: DepositAccount,
        movement: NewDepositMovement,
    ): DepositMovement
}
