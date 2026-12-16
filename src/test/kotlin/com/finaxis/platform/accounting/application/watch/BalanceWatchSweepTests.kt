package com.finaxis.platform.accounting.application.watch

import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.common.application.ConflictException
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The balance-watch step (#449): the strict comparison in both directions, the count by kind, a
 * failed read counted without stopping the others, and the bounded rotating window.
 */
class BalanceWatchSweepTests {
    private val store = FakeWatchStore()
    private val balances = mock<LedgerBalanceQuery>()
    private val proof = BalanceWatchProof(balances)

    @Test
    fun `a balance equal to the threshold is within it, in either direction`() {
        val account = watched(BalanceWatchKind.SUSPENSE, "100")
        balance(account, "100")
        assertFalse(proof.isOverThreshold(account))
        balance(account, "-100")
        assertFalse(proof.isOverThreshold(account))
    }

    @Test
    fun `a balance above the threshold is over it, a credit balance included`() {
        val account = watched(BalanceWatchKind.CLEARING, "100")
        balance(account, "100.000001")
        assertTrue(proof.isOverThreshold(account))
        balance(account, "-100.000001")
        assertTrue(proof.isOverThreshold(account))
    }

    @Test
    fun `accounts are counted by kind and a failed read is counted and stops no other`() {
        val suspenseOver = watched(BalanceWatchKind.SUSPENSE, "10").also { balance(it, "11") }
        val suspenseWithin = watched(BalanceWatchKind.SUSPENSE, "10").also { balance(it, "-9") }
        val clearingOver = watched(BalanceWatchKind.CLEARING, "10").also { balance(it, "-50") }
        val failing = watched(BalanceWatchKind.CLEARING, "10")
        whenever(
            balances.signedBalanceAsOf(
                failing.organisationId,
                failing.accountId,
                null,
                failing.businessDate,
            ),
        ).doThrow(ConflictException(code = "accounting.boom", safeDetail = "boom"))
        store.accounts += listOf(suspenseOver, suspenseWithin, clearingOver, failing)

        val tally = sweep().run()

        assertEquals(BalanceWatchTally(4, 1, 1, 1), tally)
    }

    @Test
    fun `nothing watched is an empty tally`() {
        assertEquals(BalanceWatchTally.NONE, sweep().run())
    }

    @Test
    fun `a window is bounded and a different one is read each day`() {
        repeat(5) { store.accounts += watched(BalanceWatchKind.SUSPENSE, "1") }
        whenever(balances.signedBalanceAsOf(any(), any(), any(), any())).thenReturn(BigDecimal.TEN)
        val properties = AccountingProofSweepProperties(maxWatchedAccountsPerRun = 2)

        val day0 = sweep(properties, day = 0).run()
        val day1 = sweep(properties, day = 1).run()

        assertEquals(2, day0.accounts)
        assertEquals(2, day1.accounts)
        assertEquals(listOf(2 to 0, 2 to 2), store.windowsRead)
    }

    private fun sweep(
        properties: AccountingProofSweepProperties = AccountingProofSweepProperties(),
        day: Long = 0,
    ) = BalanceWatchSweep(
        store,
        proof,
        properties,
        Clock.fixed(Instant.ofEpochSecond(day * SECONDS_PER_DAY + HOUR), ZoneOffset.UTC),
    )

    private fun watched(
        kind: BalanceWatchKind,
        threshold: String,
    ) = WatchedAccount(UUID.randomUUID(), UUID.randomUUID(), kind, BigDecimal(threshold), DATE)

    private fun balance(
        account: WatchedAccount,
        amount: String,
    ) {
        whenever(
            balances.signedBalanceAsOf(
                account.organisationId,
                account.accountId,
                null,
                account.businessDate,
            ),
        ) doReturn BigDecimal(amount)
    }

    private class FakeWatchStore : BalanceWatchSweepStore {
        val accounts = mutableListOf<WatchedAccount>()
        val windowsRead = mutableListOf<Pair<Int, Int>>()

        override fun countWatchedAccounts() = accounts.size

        override fun watchedAccounts(
            limit: Int,
            offset: Int,
        ): List<WatchedAccount> {
            windowsRead += limit to offset
            return accounts.drop(offset).take(limit)
        }
    }

    private companion object {
        val DATE: LocalDate = LocalDate.of(2026, 12, 15)
        const val SECONDS_PER_DAY = 86_400L
        const val HOUR = 3_600L
    }
}
