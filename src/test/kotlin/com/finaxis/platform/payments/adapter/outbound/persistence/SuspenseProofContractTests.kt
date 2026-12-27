package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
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
 * Unidentified money answers accounting's proof as every sub-ledger must (#577, ADR 0067 M8). The
 * rows are planted by the table owner with the foreign keys off: the proof reads the items only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SuspenseProofContractTests(
    private val provider: JooqSuspenseProof,
    private val snapshots: ProofSnapshot,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerProofContract() {
    private val proofs =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun provider(): SubledgerProofProvider = provider

    override val kind = ControlSubledgerKind.SUSPENSE

    override fun newScope() = ProofScope(uuidV7(), uuidV7(), uuidV7())

    /**
     * A receipt always has a branch, so money of no branch is of a third. An item leaves whole:
     * what stays of the one that is there is a new item of the same day.
     */
    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = database.ownerDsl.transaction { transaction ->
        val owner = transaction.dsl()
        owner.execute("SET LOCAL session_replication_role = replica")
        val left = if (signedAmount.signum() > 0) owner.close(scope, postingDate) else ZERO
        owner.plant(
            scope.organisationId,
            branchId ?: uuidV7(),
            postingDate,
            left - signedAmount,
            currencyCode,
        )
    }

    private fun DSLContext.close(
        scope: ProofScope,
        date: LocalDate,
    ): BigDecimal =
        update(SUSPENSE_ITEM)
            .set(SUSPENSE_ITEM.STATUS, "IDENTIFIED")
            .set(SUSPENSE_ITEM.CLOSED_ON, date)
            .set(SUSPENSE_ITEM.RELEASE_JOURNAL_ID, uuidV7())
            .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(scope.organisationId))
            .returning(SUSPENSE_ITEM.AMOUNT)
            .fetchSingle()
            .amount!!

    private fun DSLContext.plant(
        organisation: UUID,
        branch: UUID,
        date: LocalDate,
        amount: BigDecimal,
        currency: String,
    ) {
        insertInto(SUSPENSE_ITEM)
            .set(SUSPENSE_ITEM.ORGANISATION_ID, organisation)
            .set(SUSPENSE_ITEM.RECEIPT_ID, uuidV7())
            .set(SUSPENSE_ITEM.BRANCH_ID, branch)
            .set(SUSPENSE_ITEM.AMOUNT, amount)
            .set(SUSPENSE_ITEM.CURRENCY_CODE, currency)
            .set(SUSPENSE_ITEM.STATUS, "OPEN")
            .set(SUSPENSE_ITEM.OPENED_ON, date)
            .set(SUSPENSE_ITEM.OPENING_JOURNAL_ID, uuidV7())
            .set(SUSPENSE_ITEM.CREATED_AT, OffsetDateTime.now())
            .set(SUSPENSE_ITEM.UPDATED_AT, OffsetDateTime.now())
            .execute()
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()

    private companion object {
        val ZERO: BigDecimal = BigDecimal.ZERO
    }
}
