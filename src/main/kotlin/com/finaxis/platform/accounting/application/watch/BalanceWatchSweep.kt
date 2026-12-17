package com.finaxis.platform.accounting.application.watch

import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.application.reconciliation.ProofSweepWindow
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.common.application.ApplicationException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * A tagged account of a tenant that has an approved threshold for its kind (#449): what the sweep
 * measures. [businessDate] is the tenant's current business date, the date the balance is read as
 * of.
 */
data class WatchedAccount(
    val organisationId: UUID,
    val accountId: UUID,
    val watchKind: BalanceWatchKind,
    val thresholdAmount: BigDecimal,
    val businessDate: LocalDate,
)

/**
 * The accounts the balance-watch step considers (#449). Permission-free and cross-tenant: only
 * [BalanceWatchSweep] may use it (`ScheduledProofRuleTests`).
 */
interface BalanceWatchSweepStore {
    /**
     * How many `ACTIVE` or `INACTIVE` tagged accounts belong to a tenant with an approved
     * threshold for the tag's kind and a business date.
     */
    fun countWatchedAccounts(): Int

    /** Up to [limit] of them from [offset], in a stable order (tenant, then account). */
    fun watchedAccounts(
        limit: Int,
        offset: Int,
    ): List<WatchedAccount>
}

/**
 * What the balance-watch step of one sweep did (#449): the accounts it measured, how many of each
 * kind held more than the tenant's approved threshold, and how many measurements threw. Counts
 * only: no tenant, account or amount.
 */
data class BalanceWatchTally(
    val accounts: Int,
    val suspenseOverThreshold: Int,
    val clearingOverThreshold: Int,
    val failed: Int,
) {
    /** Constants. */
    companion object {
        /** A sweep that watched nothing. */
        val NONE = BalanceWatchTally(0, 0, 0, 0)
    }
}

/**
 * One tagged account's balance against its threshold, in one `REPEATABLE READ` read-only
 * transaction (#449). A bean of its own so the transaction boundary is proxied.
 *
 * The balance is the account's tenant-wide signed functional total as of the tenant's current
 * business date ([LedgerBalanceQuery], the checkpoint plus a bounded journal delta). The account
 * is over when its absolute value is **strictly above** the approved threshold.
 */
@Service
class BalanceWatchProof(
    private val balances: LedgerBalanceQuery,
) {
    /** True when [account] holds more than its threshold, in either direction. */
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    fun isOverThreshold(account: WatchedAccount): Boolean =
        balances
            .signedBalanceAsOf(
                account.organisationId,
                account.accountId,
                null,
                account.businessDate,
            ).abs() > account.thresholdAmount
}

/**
 * The balance-watch step of the proof sweep (#449): a bounded, rotating window of tagged accounts
 * (`finaxis.accounting.proof-sweep.max-watched-accounts-per-run`, the next window each UTC day
 * when more exist), each measured in its own transaction ([BalanceWatchProof]) so one tenant's
 * failure stops no other's. A tenant with no approved threshold for a kind has none of that
 * kind's accounts in the window, which is what "not watching" means. A failure is logged by its
 * code or class name, never its message (the V24 rule).
 */
@Service
class BalanceWatchSweep(
    private val store: BalanceWatchSweepStore,
    private val proof: BalanceWatchProof,
    private val properties: AccountingProofSweepProperties,
    private val clock: Clock,
) {
    /** Measures one window of tagged accounts. The caller decides whether the sweep is enabled. */
    fun run(): BalanceWatchTally {
        val limit = properties.maxWatchedAccountsPerRun
        val total = store.countWatchedAccounts()
        val offset = ProofSweepWindow.offset(total, limit, ProofSweepWindow.day(clock))
        val window = store.watchedAccounts(limit, offset)
        val outcomes = window.map { it.watchKind to measureOne(it) }
        return BalanceWatchTally(
            accounts = window.size,
            suspenseOverThreshold = outcomes.count { it == BalanceWatchKind.SUSPENSE to true },
            clearingOverThreshold = outcomes.count { it == BalanceWatchKind.CLEARING to true },
            failed = outcomes.count { it.second == null },
        )
    }

    /** True when over, false when within, null when the measurement threw. */
    @Suppress("TooGenericExceptionCaught")
    private fun measureOne(account: WatchedAccount): Boolean? =
        try {
            proof.isOverThreshold(account)
        } catch (ex: RuntimeException) {
            log.warn(
                "Balance watch of account {} of organisation {} failed: {}",
                account.accountId,
                account.organisationId,
                (ex as? ApplicationException)?.code ?: ex.javaClass.name,
            )
            null
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(BalanceWatchSweep::class.java)
    }
}
