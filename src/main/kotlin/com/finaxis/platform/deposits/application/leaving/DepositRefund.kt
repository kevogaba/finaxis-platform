package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.RefundStatus
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What one person was sent when an account of a leaving member closed (`V136`). */
data class DepositRefund(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val family: DepositFamily,
    val memberId: UUID,
    /** The account's branch, which decides who sees the refund. */
    val branchId: UUID,
    val memberExitId: UUID,
    /** The nominee of a member who died, or null when the member gets it. */
    val nomineeId: UUID?,
    /** The movement that took the money out of the account. */
    val movementId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val status: RefundStatus,
    /** How often it was sent. */
    val attempt: Int,
    val createdAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "DepositRefund(id=$id, status=$status)"
}

/** A refund to record: [amount] of the movement [movementId], for [nomineeId] or the member. */
data class NewDepositRefund(
    val account: DepositAccount,
    val memberExitId: UUID,
    val nomineeId: UUID?,
    val movementId: UUID,
    val amount: BigDecimal,
    val actorId: UUID,
) {
    override fun toString(): String = "NewDepositRefund(account=${account.id})"
}

/** Persistence port of `deposit_refund` (`V136`); every method is scoped to one tenant. */
interface DepositRefundStore {
    /** Records a refund that is sent for the first time. */
    fun insert(refund: NewDepositRefund): DepositRefund

    /** The refund [id], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): DepositRefund?

    /** The refund [id], locked `FOR UPDATE`, or null. */
    fun lock(
        organisationId: UUID,
        id: UUID,
    ): DepositRefund?

    /** Owes the locked [refund] again. */
    fun owe(
        refund: DepositRefund,
        actorId: UUID,
    ): DepositRefund

    /** Counts one more attempt to send the locked [refund]. */
    fun sendAgain(
        refund: DepositRefund,
        actorId: UUID,
    ): DepositRefund

    /** A page of refunds in [status] when given, of the visible branches, newest first. */
    fun page(
        scope: FamilyScope,
        status: RefundStatus?,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<DepositRefund>
}
