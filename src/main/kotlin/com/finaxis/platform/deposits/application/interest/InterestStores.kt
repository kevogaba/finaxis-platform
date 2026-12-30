package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.EarningAmount
import com.finaxis.platform.deposits.domain.EarningTerm
import com.finaxis.platform.deposits.domain.InterestRunStatus
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The accounts of one product in one branch, whose interest is worked out and posted together. */
data class InterestScope(
    val organisationId: UUID,
    val productId: UUID,
    val branchId: UUID,
    val family: DepositFamily,
    val productType: DepositProductType,
    val currencyCode: String,
)

/** One day of a scope. [lastAccountId] is how far its batches are; amounts have six decimals. */
data class InterestRun(
    val id: UUID,
    val scope: InterestScope,
    val accruedOn: LocalDate,
    val status: InterestRunStatus,
    val lastAccountId: UUID?,
    val totalAccrued: BigDecimal,
    val carriedIn: BigDecimal,
) {
    override fun toString(): String = "InterestRun(id=$id)"
}

/**
 * What an account's interest is worked out from. [movements] are those that earn from [nextDay] on
 * or later. [undoneOn] are the days from [nextDay] on when money that had already earned was
 * undone, and [history], which is read only for those, is all the account ever held. A fixed or
 * call deposit has none of these: it earns by its [terms].
 */
data class EarningAccount(
    val accountId: UUID,
    val nextDay: LocalDate,
    val balance: BigDecimal,
    val accrued: BigDecimal,
    val movements: List<EarningAmount>,
    val undoneOn: Set<LocalDate>,
    val history: List<EarningAmount>,
    val terms: List<EarningTerm>? = null,
) {
    override fun toString(): String = "EarningAccount(accountId=$accountId)"
}

/** What a batch came to: each account's interest not yet paid, and what it adds to the day. */
data class AccruedBatch(
    val accrued: Map<UUID, BigDecimal>,
    val total: BigDecimal,
    val notTakenBack: BigDecimal,
) {
    override fun toString(): String = "AccruedBatch(accounts=${accrued.size})"
}

/** Interest an account is paid: [net] is added to it, and [gross] is no longer owed. */
data class InterestShare(
    val accountId: UUID,
    val gross: BigDecimal,
    val net: BigDecimal,
) {
    override fun toString(): String = "InterestShare(accountId=$accountId)"
}

/**
 * How interest is added to accounts: after [run], dated [on], under the rules of the approved set
 * [mappingSetId], in the name of [actorId]. [part] tells the payments of one run apart.
 */
data class InterestPayout(
    val run: InterestRun,
    val mappingSetId: UUID,
    val part: UUID,
    val on: LocalDate = run.accruedOn,
    val actorId: UUID = SystemActor.ID,
)

/**
 * The persistence port of `interest_accrual_run` (`V130`). Every write is of a run its caller
 * locked with [lock], so two jobs for one tenant take turns.
 */
@Suppress("TooManyFunctions") // One method per step of a run.
interface InterestRunStore {
    /** The products and branches of [organisationId] with an account of [types] not closed. */
    fun scopes(
        organisationId: UUID,
        types: Set<DepositProductType>,
    ): List<InterestScope>

    /** The first day of [scope] that has no finished run, or null when no account has begun. */
    fun nextDay(scope: InterestScope): LocalDate?

    /** The run of [day], started when it does not exist yet. */
    fun start(
        scope: InterestScope,
        day: LocalDate,
    ): InterestRun

    /** The run [run] as it now stands, locked until the transaction ends. */
    fun lock(run: InterestRun): InterestRun

    /** Adds [batch], whose last account is [lastAccountId], to the run. */
    fun advance(
        run: InterestRun,
        batch: AccruedBatch,
        lastAccountId: UUID,
    )

    /** Ends the run: [carriedOut] was not posted; [journalEntryId] is of what was, if anything. */
    fun finish(
        run: InterestRun,
        status: InterestRunStatus,
        carriedOut: BigDecimal,
        journalEntryId: UUID?,
    )

    /** The newest finished run of [scope], or null before its first. */
    fun newestFinished(scope: InterestScope): InterestRun?

    /**
     * The newest run of [scope] when it has ended and any of the scope's waits to be paid, or
     * null.
     */
    fun paymentDue(scope: InterestScope): InterestRun?

    /** Marks every run of [scope] that waits as paid; answers how many. */
    fun paid(scope: InterestScope): Int
}

/**
 * The persistence port of what accounts earn (`V127`, `V130`). **Only the interest services may
 * use it** (`DepositLedgerRuleTests`). Each method joins the caller's transaction.
 */
interface EarnedInterestStore {
    /** The next [limit] accounts of [run] by id, locked, that have days left up to the run's. */
    fun nextToAccrue(
        run: InterestRun,
        limit: Int,
    ): List<EarningAccount>

    /** Stores what the accounts of [batch] now have earned, up to the day of [run]. */
    fun accrue(
        run: InterestRun,
        batch: AccruedBatch,
    )

    /**
     * What the next [limit] accounts of [scope] by id after [after] that earned at least
     * [atLeast] have earned, locked. Closed accounts are paid when they close.
     */
    fun nextToPay(
        scope: InterestScope,
        after: UUID?,
        atLeast: BigDecimal,
        limit: Int,
    ): Map<UUID, BigDecimal>

    /** Whether an account of [scope] has earned at least [amount]. */
    fun anyOwed(
        scope: InterestScope,
        amount: BigDecimal,
    ): Boolean

    /** Adds [shares], posted in [journalEntryId] as [paid] says, to their accounts. */
    fun pay(
        paid: InterestPayout,
        shares: List<InterestShare>,
        journalEntryId: UUID,
    )

    /** Takes [amount] off what the account [accountId], which the caller holds, has earned. */
    fun forfeit(
        organisationId: UUID,
        accountId: UUID,
        amount: BigDecimal,
        actorId: UUID,
    )

    /** How many accounts were paid with [run], by however many attempts. */
    fun paidWith(run: InterestRun): Int
}
