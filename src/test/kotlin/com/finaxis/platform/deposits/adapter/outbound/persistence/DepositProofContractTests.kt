package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import org.jooq.DSLContext
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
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
            val planted = Planted(scope.organisationId, branchId ?: uuidV7(), family)
            val account = owner.account(planted, currencyCode)
            owner.movement(planted, account, postingDate, signedAmount.negate())
        }
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()

    private data class Planted(
        val organisation: UUID,
        val branch: UUID,
        val family: String,
    )

    private fun DSLContext.account(
        planted: Planted,
        currency: String,
    ): UUID {
        val now = OffsetDateTime.now()
        val code = "P" + uuidV7().toString().takeLast(12).uppercase()
        val type = if (planted.family == "BOSA") "MEMBER_DEPOSIT" else "ORDINARY"
        val product =
            insertInto(DEPOSIT_PRODUCT)
                .set(DEPOSIT_PRODUCT.ORGANISATION_ID, planted.organisation)
                .set(DEPOSIT_PRODUCT.CODE, code)
                .set(DEPOSIT_PRODUCT.NAME, "Deposits in $currency")
                .set(DEPOSIT_PRODUCT.DEPOSIT_FAMILY, planted.family)
                .set(DEPOSIT_PRODUCT.PRODUCT_TYPE, type)
                .set(DEPOSIT_PRODUCT.CURRENCY_CODE, currency)
                .set(DEPOSIT_PRODUCT.CREATED_AT, now)
                .set(DEPOSIT_PRODUCT.UPDATED_AT, now)
                .returning(DEPOSIT_PRODUCT.ID)
                .fetchSingle()
                .id!!
        return insertInto(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.ORGANISATION_ID, planted.organisation)
            .set(DEPOSIT_ACCOUNT.MEMBER_ID, uuidV7())
            .set(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID, product)
            .set(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY, planted.family)
            .set(DEPOSIT_ACCOUNT.BRANCH_ID, planted.branch)
            .set(DEPOSIT_ACCOUNT.ACCOUNT_NUMBER, "M-$code")
            .set(DEPOSIT_ACCOUNT.STATUS, "OPEN")
            .set(DEPOSIT_ACCOUNT.OPENED_ON, LocalDate.of(2026, 8, 10))
            .set(DEPOSIT_ACCOUNT.CREATED_AT, now)
            .set(DEPOSIT_ACCOUNT.UPDATED_AT, now)
            .returning(DEPOSIT_ACCOUNT.ID)
            .fetchSingle()
            .id!!
    }

    private fun DSLContext.movement(
        planted: Planted,
        account: UUID,
        date: LocalDate,
        amount: BigDecimal,
    ) {
        insertInto(DEPOSIT_MOVEMENT)
            .set(DEPOSIT_MOVEMENT.ORGANISATION_ID, planted.organisation)
            .set(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID, account)
            .set(DEPOSIT_MOVEMENT.DEPOSIT_FAMILY, planted.family)
            .set(
                DEPOSIT_MOVEMENT.MOVEMENT_TYPE,
                if (amount.signum() > 0) "CREDIT" else "OFFSET",
            ).set(DEPOSIT_MOVEMENT.AMOUNT, amount)
            .set(DEPOSIT_MOVEMENT.VALUE_DATE, date)
            .set(DEPOSIT_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
            .set(DEPOSIT_MOVEMENT.JOURNAL_ENTRY_ID, uuidV7())
            .set(DEPOSIT_MOVEMENT.CREATED_AT, OffsetDateTime.now())
            .execute()
    }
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
