package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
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
 * The tills answer accounting's proof as every sub-ledger must (#574, ADR 0067 M10). The rows are
 * planted by the table owner with the foreign keys off: the proof reads tills and movements, and
 * nothing of the sessions or journals behind them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TellerCashProofContractTests(
    private val provider: JooqTellerCashProof,
    private val snapshots: ProofSnapshot,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerProofContract() {
    private val proofs =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun provider(): SubledgerProofProvider = provider

    override val kind = ControlSubledgerKind.TELLER_CASH

    override fun newScope() = ProofScope(uuidV7(), uuidV7(), uuidV7())

    /** A till always has a branch, so a movement of no branch is one of a third. */
    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = database.ownerDsl.transaction { transaction ->
        val owner = transaction.dsl()
        owner.execute("SET LOCAL session_replication_role = replica")
        val till = owner.plantTill(scope.organisationId, branchId ?: uuidV7(), currencyCode)
        owner.plantMovement(scope.organisationId, till, postingDate, signedAmount)
    }

    private fun DSLContext.plantTill(
        organisation: UUID,
        branch: UUID,
        currency: String,
    ): UUID =
        insertInto(TILL)
            .set(TILL.ORGANISATION_ID, organisation)
            .set(TILL.BRANCH_ID, branch)
            .set(TILL.CODE, "T" + uuidV7().toString().takeLast(12).uppercase())
            .set(TILL.NAME, "Till")
            .set(TILL.KIND, "TILL")
            .set(TILL.CURRENCY_CODE, currency)
            .set(TILL.CASH_LIMIT, BigDecimal("1000000"))
            .set(TILL.CASH_BALANCE, BigDecimal.ZERO)
            .set(TILL.STATUS, "ACTIVE")
            .set(TILL.CREATED_AT, OffsetDateTime.now())
            .set(TILL.UPDATED_AT, OffsetDateTime.now())
            .returning(TILL.ID)
            .fetchSingle()
            .id!!

    private fun DSLContext.plantMovement(
        organisation: UUID,
        till: UUID,
        date: LocalDate,
        amount: BigDecimal,
    ) {
        insertInto(TILL_MOVEMENT)
            .set(TILL_MOVEMENT.ORGANISATION_ID, organisation)
            .set(TILL_MOVEMENT.TILL_ID, till)
            .set(TILL_MOVEMENT.TILL_SESSION_ID, uuidV7())
            .set(TILL_MOVEMENT.MOVEMENT_TYPE, if (amount.signum() > 0) "OVER" else "SHORT")
            .set(TILL_MOVEMENT.AMOUNT, amount)
            .set(TILL_MOVEMENT.BUSINESS_DATE, date)
            .set(TILL_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
            .set(TILL_MOVEMENT.JOURNAL_ENTRY_ID, uuidV7())
            .set(TILL_MOVEMENT.CREATED_AT, OffsetDateTime.now())
            .execute()
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()
}
