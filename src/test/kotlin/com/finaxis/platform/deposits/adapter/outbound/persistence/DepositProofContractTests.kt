package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Each family of deposits answers accounting's proof as every sub-ledger must (#591, ADR 0068 D2).
 * The rows are planted by the table owner with the foreign keys off: the proof reads movements,
 * accounts and products, and nothing of the journals or members behind them. Every planted row has
 * a twin of the other family, which the answer must not count.
 */
abstract class DepositProofContract(
    private val snapshots: ProofSnapshot,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerProofContract() {
    /** The family's code and the other's. */
    protected abstract val families: Pair<String, String>

    private val proofs =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun newScope() = ProofScope(uuidV7(), uuidV7(), uuidV7())

    /** A deposit account always has a branch, so a movement of no branch is one of a third. */
    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = database.ownerDsl.transaction { transaction ->
        val owner = transaction.dsl()
        owner.execute("SET LOCAL session_replication_role = replica")
        families.toList().forEach { family ->
            val planted = PlantedDeposit(scope.organisationId, branchId ?: uuidV7(), family)
            val account = owner.plantAccount(planted, currencyCode)
            owner.plantMovement(planted, account, postingDate, signedAmount.negate())
        }
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()
}

/** The proof of the non-withdrawable deposits. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BosaDepositProofContractTests(
    private val provider: BosaDepositProof,
    snapshots: ProofSnapshot,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : DepositProofContract(snapshots, database, transactionManager) {
    override val families = "BOSA" to "FOSA"
    override val kind = ControlSubledgerKind.MEMBER_DEPOSITS

    override fun provider(): SubledgerProofProvider = provider
}

/** The proof of the withdrawable savings. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SavingsDepositProofContractTests(
    private val provider: SavingsDepositProof,
    snapshots: ProofSnapshot,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : DepositProofContract(snapshots, database, transactionManager) {
    override val families = "FOSA" to "BOSA"
    override val kind = ControlSubledgerKind.SAVINGS_DEPOSITS

    override fun provider(): SubledgerProofProvider = provider
}
