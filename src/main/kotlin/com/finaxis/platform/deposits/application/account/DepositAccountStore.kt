package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountDetails
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositBeneficiary
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTarget
import com.finaxis.platform.deposits.domain.HeldMoney
import com.finaxis.platform.deposits.domain.InterestRoute
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * A member's account of one product, with what it holds. The child of a `CHILDREN` account is not
 * here: [DepositAccountStore.beneficiary] reads it where it is needed. The string form holds no
 * name or amount.
 */
data class DepositAccount(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val depositProductId: UUID,
    val family: DepositFamily,
    val productCode: String,
    val productName: String,
    val productType: DepositProductType,
    val currencyCode: String,
    val branchId: UUID,
    val accountNumber: String,
    val name: String?,
    val target: DepositTarget?,
    val interestRoute: InterestRoute?,
    val status: DepositAccountStatus,
    val openedOn: LocalDate,
    val dormantSince: LocalDate?,
    val closedOn: LocalDate?,
    val ledgerBalance: BigDecimal,
    /** What holds keep in the account. */
    val held: HeldMoney,
    val accruedInterest: BigDecimal,
    val lastMemberActivityOn: LocalDate?,
    /** Whether a term of a fixed or call deposit runs: until it ends the money stays as it is. */
    val termRunning: Boolean,
    val rowVersion: Long,
) {
    /** The balance less everything held; below zero while a legal order names more than it. */
    val available: BigDecimal get() = ledgerBalance - held.total

    override fun toString(): String = "DepositAccount(id=$id, status=$status)"
}

/** An empty account to open. Its string form holds no typed text. */
data class NewDepositAccount(
    val product: DepositProduct,
    val memberId: UUID,
    val branchId: UUID,
    /** The start of its number, which a counter follows when it is taken. */
    val numberStem: String,
    val details: DepositAccountDetails,
    val interestRoute: InterestRoute?,
    val openedOn: LocalDate,
    val openedBy: UUID,
) {
    override fun toString(): String = "NewDepositAccount(product=${product.id})"
}

/** What a member agreed to pay each month from [effectiveFrom] on (ADR 0068 N4). */
data class ContributionPlan(
    val id: UUID,
    val depositAccountId: UUID,
    val monthlyAmount: BigDecimal,
    val effectiveFrom: LocalDate,
    val createdAt: Instant,
    val createdBy: UUID?,
) {
    override fun toString(): String = "ContributionPlan(id=$id, effectiveFrom=$effectiveFrom)"
}

/**
 * The write port of `deposit_account` and `deposit_contribution_plan` (`V127`), but for what an
 * account holds, which only [DepositPositionStore] writes. Every method is scoped to one tenant
 * and joins the caller's transaction.
 */
interface DepositAccountStore {
    /**
     * Opens an empty account, which the caller then holds, or answers null when another
     * transaction opened one like it first.
     */
    fun open(account: NewDepositAccount): DepositAccount?

    /** The account [id] in [scope], locked with its balance, or null. */
    fun lock(
        scope: FamilyScope,
        id: UUID,
    ): DepositAccount?

    /** Replaces what is stated about [account], the locked one. */
    fun changeDetails(
        account: DepositAccount,
        details: DepositAccountDetails,
        actorId: UUID,
    )

    /** Records where the yearly interest of the locked [account] goes; null for the by-laws'. */
    fun chooseInterestRoute(
        account: DepositAccount,
        route: InterestRoute?,
        actorId: UUID,
    )

    /** Moves the locked [account] to [status]; [on] is since when, for `DORMANT` and `CLOSED`. */
    fun changeStatus(
        account: DepositAccount,
        status: DepositAccountStatus,
        actorId: UUID,
        on: LocalDate? = null,
    )

    /** Records that the member came for the locked [account] on [on], without moving money. */
    fun seen(
        account: DepositAccount,
        on: LocalDate,
        actorId: UUID,
    )

    /** Adds what the member agreed to pay each month from [effectiveFrom] on. */
    fun addPlan(
        account: DepositAccount,
        monthlyAmount: BigDecimal,
        effectiveFrom: LocalDate,
        actorId: UUID,
    ): ContributionPlan

    /** The child the account is for, opened from its envelopes, or null. */
    fun beneficiary(
        organisationId: UUID,
        accountId: UUID,
    ): DepositBeneficiary?
}
