package com.finaxis.platform.accounting.subledger

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.accounting.application.reconciliation.SubledgerDetailPolicy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The conformance suite every [SubledgerProofProvider] must pass (#362, RUL-10).
 *
 * A future savings, share or loan module extends this, points [provider] at its own implementation
 * and [record] at its own writes, and inherits the obligations of `INV-14`'s proof port rather than
 * re-deriving them. They are **executable** because a port stated only in KDoc is one each module
 * reads slightly differently, and the differences surface as permanent false breaks, or as a
 * match that hides a real one. This is [SubledgerStatementContract]'s sibling for the other port:
 * that one is *"what happened to this position"*, this one is *"what did your ledger total"*.
 *
 * The obligations, each a test below:
 *
 * 1. **Sign.** The balance is in the general ledger's convention, debits positive and credits
 *    negative, so a deposit of 1,000 is `-1000`.
 * 2. **A null branch means every branch.** The opposite of a journal line, where a null branch is
 *    head office. A provider that reads null as head office reports a fraction of the ledger and
 *    makes every default, tenant-wide reconciliation a permanent `BREAK`.
 * 3. **A scope with no positions reports zero** (a null aggregate, or a zero one with no
 *    positions), and one tenant's positions never appear in another's.
 * 4. **As of means as of.** A movement dated on the date counts, one after it does not.
 * 5. **The currency is the one asked for.** The aggregate is in it, and a position held in
 *    another currency is not in it: a tenant with a USD control account and a KES one has two
 *    proofs, and a provider that sums both reports a false `BREAK` on each (#446).
 * 6. **Detail is references only** ([SubledgerDetailPolicy]).
 * 7. **The provider reads accounting's snapshot, not the newest state.** Accounting reads the
 * general-ledger side inside one `REPEATABLE READ` transaction and hands the provider that
 * transaction's exported snapshot. A provider that reads on a connection of its own and does not
 * adopt it sees a posting committed mid-proof that accounting's side did not, and records a false
 * `BREAK` or hides a real one behind a `MATCHED`. It must adopt the snapshot, or **throw**: no
 * evidence is better than evidence that quietly means nothing.
 *
 * What it does not do is prescribe storage. A module owns its rows, its connection handling and its
 * transaction boundaries; this asks only that the answers come out right. The checks are public
 * functions, called by the `@Test` methods, so a meta-test can run them against a deliberately
 * defective provider and prove that the suite fails it: a conformance suite that cannot fail is a
 * document with a test-shaped wrapper.
 *
 * Extending classes supply [provider], [kind], [newScope], [record] and [inProofTransaction].
 */
abstract class SubledgerProofContract {
    /** One tenant's sub-ledger scope: the organisation and two of its branches. */
    data class ProofScope(
        val organisationId: UUID,
        val branchA: UUID,
        val branchB: UUID,
    )

    /** The provider under test. */
    protected abstract fun provider(): SubledgerProofProvider

    /** A control class the provider owns, which every query in the suite names. */
    protected abstract val kind: ControlSubledgerKind

    /** A fresh scope: an organisation and two branches the provider holds no positions for. */
    protected abstract fun newScope(): ProofScope

    /**
     * Records one movement in the provider's own ledger, [signedAmount] being the movement's effect
     * **in the general ledger's convention** (a deposit of 1,000 is `-1000`), dated [postingDate],
     * in [branchId] or, when it is null, in no branch (head office).
     *
     * **It must commit before it returns, on a connection of its own.** The snapshot scenario calls
     * it while a proof transaction is open and needs the write to be visible to everyone else,
     * which a write joining the caller's transaction would not be.
     */
    protected abstract fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String = currency,
    )

    /**
     * Runs [block] the way accounting runs a proof: inside one `REPEATABLE READ` transaction,
     * handing it that transaction's exported snapshot id, and keeping the transaction open until it
     * returns.
     */
    protected abstract fun <T> inProofTransaction(block: (snapshotId: String) -> T): T

    /** The currency every query asks for. */
    protected open val currency: String = "KES"

    /** A currency other than [currency], in which the provider also holds positions. */
    protected open val otherCurrency: String = "USD"

    @Test
    fun `a balance is in the ledger's sign convention`() = checkSignConvention()

    @Test
    fun `a null branch means every branch, not head office`() = checkNullBranchMeansEveryBranch()

    @Test
    fun `a scope with no positions reports zero, and tenants do not see each other`() =
        checkEmptyAndIsolatedScopes()

    @Test
    fun `a movement counts on its own date and not before it`() = checkAsOfBoundary()

    @Test
    fun `the aggregate is in the currency asked for`() = checkCurrency()

    @Test
    fun `positions in another currency are not in the aggregate`() = checkOtherCurrencyExcluded()

    @Test
    fun `detail is references, counts, flags and dates`() = checkDetailContract()

    @Test
    fun `the provider reads accounting's snapshot and not the newest state`() =
        checkSnapshotAdoption()

    /** Obligation 1. */
    fun checkSignConvention() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-1000.00"))
        record(scope, scope.branchA, DAY_2, BigDecimal("250.00"))

        assertSame(
            "-750.00",
            balanceOf(scope, null, DAY_2),
            "deposits negative, withdrawals positive",
        )
    }

    /** Obligation 2. */
    fun checkNullBranchMeansEveryBranch() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-300.00"))
        record(scope, scope.branchB, DAY_1, BigDecimal("-200.00"))
        record(scope, null, DAY_1, BigDecimal("-100.00"))

        assertSame(
            "-600.00",
            balanceOf(scope, null, DAY_1),
            "null is every branch, head office too",
        )
        assertSame("-300.00", balanceOf(scope, scope.branchA, DAY_1), "a named branch is only it")
        assertSame("-200.00", balanceOf(scope, scope.branchB, DAY_1))
    }

    /** Obligation 3. */
    fun checkEmptyAndIsolatedScopes() {
        val scope = newScope()
        val other = newScope()
        record(other, other.branchA, DAY_1, BigDecimal("-500.00"))

        val aggregate = ask(scope, null, DAY_1)

        assertSame("0", aggregate?.balance ?: BigDecimal.ZERO, "no positions is zero")
        assertEquals(0L, aggregate?.positionCount ?: 0L, "and no positions")
        assertSame("-500.00", balanceOf(other, null, DAY_1), "the other tenant's own is intact")
    }

    /** Obligation 4. */
    fun checkAsOfBoundary() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-100.00"))
        record(scope, scope.branchA, DAY_2, BigDecimal("-50.00"))
        record(scope, scope.branchA, DAY_3, BigDecimal("-25.00"))

        assertSame("-100.00", balanceOf(scope, null, DAY_1), "the first day's own movement counts")
        assertSame("-150.00", balanceOf(scope, null, DAY_2))
        assertSame("0", balanceOf(scope, null, DAY_1.minusDays(1)), "nothing before the first")
    }

    /** Obligation 5. */
    fun checkCurrency() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-100.00"))

        assertEquals(currency, requireNotNull(ask(scope, null, DAY_1)).currencyCode)
    }

    /** Obligation 5, the other half: a position in another currency stays out. */
    fun checkOtherCurrencyExcluded() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-100.00"))
        record(scope, scope.branchA, DAY_1, BigDecimal("-7000.00"), otherCurrency)

        assertSame(
            "-100.00",
            balanceOf(scope, null, DAY_1),
            "a position in $otherCurrency is not part of the $currency aggregate",
        )
        assertEquals(1L, requireNotNull(ask(scope, null, DAY_1)).positionCount)
    }

    /** Obligation 6. */
    fun checkDetailContract() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-100.00"))

        val aggregate = requireNotNull(ask(scope, null, DAY_1))

        // Throws InvalidOperationException for a name, a sentence, a nested object, a list...
        SubledgerDetailPolicy.requireWithinContract(aggregate.detail)
    }

    /** Obligation 7. */
    fun checkSnapshotAdoption() {
        val scope = newScope()
        record(scope, scope.branchA, DAY_1, BigDecimal("-1000.00"))

        val outcome =
            inProofTransaction { snapshotId ->
                // Committed after accounting's snapshot was taken, from a connection of its own.
                record(scope, scope.branchA, DAY_1, BigDecimal("-500.00"))
                runCatching { provider().aggregate(query(scope, null, DAY_1, snapshotId)) }
            }

        // The write above really committed: a fresh read sees it. Without this a provider that
        // reads the newest state would pass whenever the write failed to reach it.
        assertSame("-1500.00", balanceOf(scope, null, DAY_1), "the mid-proof write committed")
        outcome.onSuccess { aggregate ->
            assertSame(
                "-1000.00",
                aggregate?.balance ?: BigDecimal.ZERO,
                "the proof's snapshot predates the mid-proof write, so the provider must not " +
                    "see it: it read the newest state instead of adopting the snapshot",
            )
        }
        // A provider that cannot honour the snapshot may refuse: no evidence beats wrong evidence.
    }

    private fun balanceOf(
        scope: ProofScope,
        branchId: UUID?,
        asOf: LocalDate,
    ): BigDecimal = ask(scope, branchId, asOf)?.balance ?: BigDecimal.ZERO

    /** One query, in a proof transaction as accounting asks it. */
    private fun ask(
        scope: ProofScope,
        branchId: UUID?,
        asOf: LocalDate,
    ): SubledgerAggregate? =
        inProofTransaction { snapshotId ->
            provider().aggregate(query(scope, branchId, asOf, snapshotId))
        }

    private fun query(
        scope: ProofScope,
        branchId: UUID?,
        asOf: LocalDate,
        snapshotId: String,
    ) = SubledgerProofQuery(
        organisationId = scope.organisationId,
        branchId = branchId,
        kind = kind,
        asOfDate = asOf,
        currencyCode = currency,
        snapshotId = snapshotId,
    )

    private fun assertSame(
        expected: String,
        actual: BigDecimal,
        message: String? = null,
    ) {
        assertTrue(
            BigDecimal(expected).compareTo(actual) == 0,
            "expected $expected but the provider reported $actual" +
                message?.let { ": $it" }.orEmpty(),
        )
    }

    /** The dates the suite's scenarios use. */
    protected companion object {
        val DAY_1: LocalDate = LocalDate.of(2026, 8, 10)
        val DAY_2: LocalDate = LocalDate.of(2026, 8, 11)
        val DAY_3: LocalDate = LocalDate.of(2026, 8, 12)
    }
}
