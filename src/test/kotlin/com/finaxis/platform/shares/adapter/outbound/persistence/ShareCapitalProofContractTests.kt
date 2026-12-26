package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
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
        val account = owner.account(scope.organisationId, branchId ?: uuidV7(), currencyCode)
        owner.movement(scope.organisationId, account, postingDate, signedAmount.negate())
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()

    private fun DSLContext.account(
        organisation: UUID,
        branch: UUID,
        currency: String,
    ): UUID {
        val now = OffsetDateTime.now()
        val code = "P" + uuidV7().toString().takeLast(12).uppercase()
        val product =
            insertInto(SHARE_PRODUCT)
                .set(SHARE_PRODUCT.ORGANISATION_ID, organisation)
                .set(SHARE_PRODUCT.CODE, code)
                .set(SHARE_PRODUCT.NAME, "Shares in $currency")
                .set(SHARE_PRODUCT.SHARE_CLASS, "VOLUNTARY")
                .set(SHARE_PRODUCT.CURRENCY_CODE, currency)
                .set(SHARE_PRODUCT.CREATED_AT, now)
                .set(SHARE_PRODUCT.UPDATED_AT, now)
                .returning(SHARE_PRODUCT.ID)
                .fetchSingle()
                .id!!
        return insertInto(SHARE_ACCOUNT)
            .set(SHARE_ACCOUNT.ORGANISATION_ID, organisation)
            .set(SHARE_ACCOUNT.MEMBER_ID, uuidV7())
            .set(SHARE_ACCOUNT.SHARE_PRODUCT_ID, product)
            .set(SHARE_ACCOUNT.BRANCH_ID, branch)
            .set(SHARE_ACCOUNT.ACCOUNT_NUMBER, "M-$code")
            .set(SHARE_ACCOUNT.STATUS, "OPEN")
            .set(SHARE_ACCOUNT.OPENED_ON, DAY_1)
            .set(SHARE_ACCOUNT.CREATED_AT, now)
            .set(SHARE_ACCOUNT.UPDATED_AT, now)
            .returning(SHARE_ACCOUNT.ID)
            .fetchSingle()
            .id!!
    }

    private fun DSLContext.movement(
        organisation: UUID,
        account: UUID,
        date: LocalDate,
        amount: BigDecimal,
    ) {
        val type = if (amount.signum() > 0) "CONTRIBUTION" else "REFUND"
        insertInto(SHARE_MOVEMENT)
            .set(SHARE_MOVEMENT.ORGANISATION_ID, organisation)
            .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account)
            .set(SHARE_MOVEMENT.MOVEMENT_TYPE, type)
            .set(SHARE_MOVEMENT.AMOUNT, amount)
            .set(SHARE_MOVEMENT.VALUE_DATE, date)
            .set(SHARE_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
            .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, uuidV7())
            .set(SHARE_MOVEMENT.CREATED_AT, OffsetDateTime.now())
            .execute()
    }
}
