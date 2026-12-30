package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.declaration.DeclaredShare
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What of a member's deposits waits for somebody, whatever their accounts hold. */
data class UnfinishedDeposits(
    /** A request on an account that nobody decided. */
    val requested: Boolean,
    /** An offset against a loan that nobody decided. */
    val offsetting: Boolean,
    /** A line of the opening balances that wait to be posted. */
    val opening: Boolean,
    /** A notice of a withdrawal that was neither paid nor cancelled. */
    val withdrawing: Boolean,
    /** A standing instruction that has not ended. */
    val instructed: Boolean,
    /** Savings that may be unclaimed. */
    val unclaimed: Boolean,
    /** A year's interest on one of their products that is declared and not posted. */
    val declaring: Boolean,
)

/** Reads what closing the accounts of a member who leaves takes; one tenant, no permission. */
interface LeavingDeposits {
    /** The member's accounts that are not closed, by id. */
    fun accounts(
        organisationId: UUID,
        memberId: UUID,
    ): List<DepositAccount>

    /** What still waits; [batchId] is the opening batch that is not posted, if any. */
    fun unfinished(
        organisationId: UUID,
        memberId: UUID,
        batchId: UUID?,
    ): UnfinishedDeposits

    /** The declared shares [account] is owed, the oldest declaration first. */
    fun sharesOwed(account: DepositAccount): List<DeclaredShare>

    /**
     * The balances of [account] added up over the days since the last year whose interest was
     * posted, up to the day before [today]. A movement that was undone counts for nothing.
     */
    fun balanceDays(
        account: DepositAccount,
        today: LocalDate,
    ): BigDecimal

    /** The approved rate for members who leave on [today] with [account], or null. */
    fun interimRate(
        account: DepositAccount,
        today: LocalDate,
    ): InterestDeclaration?
}
