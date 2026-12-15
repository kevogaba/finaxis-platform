package com.finaxis.platform.accounting.subledger

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The proof conformance suite, run against a correct provider over a real sub-ledger on PostgreSQL.
 *
 * What keeps [SubledgerProofContract] from being a document with a test-shaped wrapper: every
 * obligation it states is demonstrated here against a provider that reads on a connection of its
 * own and adopts accounting's exported snapshot, so a product module extending the suite inherits
 * assertions known to be satisfiable. The sibling meta-test below proves the other half, that the
 * suite fails a provider that breaks one.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ScratchSubledgerProofContractTests(
    dataSource: DataSource,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
    snapshots: ProofSnapshot,
) : ScratchProofContract(
        ScratchSubledger(dataSource, transactionManager, database.ownerDataSource),
        transactionManager,
        snapshots,
        ScratchProofProvider.Defect.NONE,
    )

/**
 * The suite fails a provider that breaks an obligation, and says which (#362, RUL-10).
 *
 * A conformance suite that cannot fail proves nothing, and the defects below are the ones the
 * review named: reading outside accounting's snapshot, reading a null branch as head office, and a
 * sign error. Each is planted in an otherwise correct provider, and only the check for that
 * obligation is expected to catch it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SubledgerProofContractDetectsDefectsTests(
    private val dataSource: DataSource,
    private val database: IsolatedPostgresDatabase,
    private val transactionManager: PlatformTransactionManager,
    private val snapshots: ProofSnapshot,
) {
    private fun suiteWith(defect: ScratchProofProvider.Defect): ScratchProofContract =
        object : ScratchProofContract(
            ScratchSubledger(dataSource, transactionManager, database.ownerDataSource),
            transactionManager,
            snapshots,
            defect,
        ) {}

    @Test
    fun `a provider that reads outside accounting's snapshot fails the snapshot obligation`() {
        val suite = suiteWith(ScratchProofProvider.Defect.IGNORES_SNAPSHOT)

        val failure = assertFailsWith<AssertionError> { suite.checkSnapshotAdoption() }

        assertTrue(
            "read the newest state" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
        // And only that obligation: it reads the right numbers everywhere else.
        suite.checkSignConvention()
        suite.checkNullBranchMeansEveryBranch()
        suite.checkAsOfBoundary()
    }

    @Test
    fun `a provider that reads a null branch as head office fails the branch obligation`() {
        val suite = suiteWith(ScratchProofProvider.Defect.NULL_MEANS_HEAD_OFFICE)

        val failure = assertFailsWith<AssertionError> { suite.checkNullBranchMeansEveryBranch() }

        assertTrue(
            "null is every branch" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
    }

    @Test
    fun `a provider that reports credits as positive fails the sign obligation`() {
        val suite = suiteWith(ScratchProofProvider.Defect.CREDITS_POSITIVE)

        val failure = assertFailsWith<AssertionError> { suite.checkSignConvention() }

        assertTrue(
            "deposits negative" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
    }

    @Test
    fun `a provider that sums every currency fails the currency obligation`() {
        val suite = suiteWith(ScratchProofProvider.Defect.IGNORES_CURRENCY)

        val failure = assertFailsWith<AssertionError> { suite.checkOtherCurrencyExcluded() }

        assertTrue(
            "is not part of the" in failure.message.orEmpty(),
            "failed for the wrong reason: ${failure.message}",
        )
        // And only that obligation: with one currency held it reads the right numbers.
        suite.checkSignConvention()
        suite.checkAsOfBoundary()
    }
}
