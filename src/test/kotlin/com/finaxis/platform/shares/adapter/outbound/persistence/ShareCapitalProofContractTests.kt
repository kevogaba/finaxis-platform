package com.finaxis.platform.shares.adapter.outbound.persistence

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
 * The share sub-ledger answers accounting's proof as every sub-ledger must (#557, ADR 0064 D1).
 * The rows are planted by the table owner with the foreign keys off: the proof reads movements,
 * accounts and products, and nothing of the journals or members behind them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareCapitalProofContractTests(
    private val provider: JooqShareCapitalProof,
    private val snapshots: ProofSnapshot,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerProofContract() {
    private val proofs =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun provider(): SubledgerProofProvider = provider

    override val kind = ControlSubledgerKind.SHARE_CAPITAL

    override fun newScope() = ProofScope(uuidV7(), uuidV7(), uuidV7())

    /** A share account always has a branch, so a movement of no branch is one of a third. */
    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = database.ownerDsl.transaction { transaction ->
        val owner = transaction.dsl()
        owner.execute("SET LOCAL session_replication_role = replica")
        val account =
            owner.plantAccount(scope.organisationId, branchId ?: uuidV7(), currencyCode)
        owner.plantMovement(scope.organisationId, account, postingDate, signedAmount.negate())
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()
}
