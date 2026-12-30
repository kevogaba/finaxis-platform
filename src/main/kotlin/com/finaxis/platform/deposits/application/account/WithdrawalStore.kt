package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.WithdrawalStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** When a member announced a withdrawal, and the first day it is paid. */
data class WithdrawalNotice(
    val givenOn: LocalDate,
    val availableOn: LocalDate,
)

/** How a withdrawal was paid out of its account. */
data class WithdrawalPayment(
    val movementId: UUID,
    /** What payments calls the payout; its state is payments' to tell. */
    val payoutId: UUID,
    /** How it was to be paid when it was asked for; staff may have changed it since. */
    val channel: PayoutChannel,
    /** The signatories who signed, by member id. */
    val signedBy: Set<UUID>,
)

/** Savings a member takes out, or announced that they will (`V132`). */
data class SavingsWithdrawal(
    val id: UUID,
    val organisationId: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val amount: BigDecimal,
    val status: WithdrawalStatus,
    val notice: WithdrawalNotice?,
    /** Set once it was `POSTED`. */
    val payment: WithdrawalPayment?,
    val requestedBy: UUID,
    val requestedAt: Instant,
    val rowVersion: Long,
) {
    override fun toString(): String = "SavingsWithdrawal(id=$id, status=$status)"
}

/** Which withdrawals to list; a null filter leaves it open. */
data class WithdrawalFilter(
    val accountId: UUID? = null,
    val status: WithdrawalStatus? = null,
)

/** Persistence port of `savings_withdrawal` (`V132`), scoped to one tenant. */
interface WithdrawalStore {
    /** Records that [amount] of [account] was announced. */
    fun announce(
        account: DepositAccount,
        amount: BigDecimal,
        notice: WithdrawalNotice,
        actorId: UUID,
    ): SavingsWithdrawal

    /** Records the withdrawal [id] of [amount] that was paid out of [account] at once. */
    fun record(
        account: DepositAccount,
        id: UUID,
        amount: BigDecimal,
        payment: WithdrawalPayment,
        actorId: UUID,
    ): SavingsWithdrawal

    /** Records how the locked [withdrawal], a notice, was paid. */
    fun markPosted(
        withdrawal: SavingsWithdrawal,
        payment: WithdrawalPayment,
        actorId: UUID,
    ): SavingsWithdrawal

    /** Records that the locked [withdrawal], a notice, was taken back. */
    fun cancel(
        withdrawal: SavingsWithdrawal,
        actorId: UUID,
    ): SavingsWithdrawal

    /** Records that the money of the posted withdrawal [id] is in its account again. */
    fun markReturned(
        organisationId: UUID,
        id: UUID,
        actorId: UUID,
    )

    /** The withdrawal [id], held `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        scope: FamilyScope,
        id: UUID,
        forUpdate: Boolean = false,
    ): SavingsWithdrawal?

    /** A page of withdrawals in the visible branches (null: all), newest first. */
    fun page(
        scope: FamilyScope,
        filter: WithdrawalFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): DepositPage<SavingsWithdrawal>

    /** How many withdrawals of [account] in the month of [date] stand. */
    fun countInMonthOf(
        account: DepositAccount,
        date: LocalDate,
    ): Int
}
