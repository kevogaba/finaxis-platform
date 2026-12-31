package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import com.finaxis.platform.accounting.subledger.SubledgerProofContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.domain.LoanParts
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
 * Each part of what members owe answers accounting's proof as every sub-ledger must (#609, ADR 0069
 * N9). The rows are planted by the table owner with the foreign keys off: the proof reads movements
 * and loans, and nothing of the journals or members behind them. Every planted movement also moves
 * the other part, which the answer must not count.
 */
abstract class LoanProofContract(
    private val snapshots: ProofSnapshot,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerProofContract() {
    /** A movement of [amount] in the part under proof, and of [noise] in the other. */
    protected abstract fun parts(
        amount: BigDecimal,
        noise: BigDecimal,
    ): LoanParts

    private val proofs =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun newScope() = ProofScope(uuidV7(), uuidV7(), uuidV7())

    /** A loan always has a branch, so a movement of no branch is one of a third. */
    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = database.ownerDsl.transaction { transaction ->
        val owner = transaction.dsl()
        owner.execute("SET LOCAL session_replication_role = replica")
        val loan = owner.plantLoan(scope.organisationId, branchId ?: uuidV7(), currencyCode)
        owner.plantMovement(
            scope.organisationId,
            loan,
            postingDate,
            parts(signedAmount, BigDecimal("77")),
        )
    }

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        checkNotNull(proofs.execute { runCatching { block(snapshots.currentSnapshotId()) } })
            .getOrThrow()

    private fun DSLContext.plantLoan(
        organisation: UUID,
        branch: UUID,
        currency: String,
    ): UUID =
        newRecord(LOAN_ACCOUNT)
            .apply {
                organisationId = organisation
                loanNumber = "L-${uuidV7()}"
                memberId = uuidV7()
                branchId = branch
                loanProductVersionId = uuidV7()
                currencyCode = currency
                annualRate = BigDecimal.TEN
                approvedPrincipal = BigDecimal.TEN
                instalments = 1
                scheduleVersion = 1
                status = "ACTIVE"
                disbursedOn = START
                maturesOn = START
                createdAt = OffsetDateTime.now()
                updatedAt = OffsetDateTime.now()
                insert()
            }.id!!

    /** An undoing, because it alone may have any sign. */
    private fun DSLContext.plantMovement(
        organisation: UUID,
        loan: UUID,
        date: LocalDate,
        parts: LoanParts,
    ) {
        newRecord(LOAN_MOVEMENT).apply {
            organisationId = organisation
            loanAccountId = loan
            movementType = "REVERSAL"
            principal = parts.principal
            interest = parts.interest
            fees = parts.fees
            penalty = parts.penalty
            valueDate = date
            sourceReference = "planted-${uuidV7()}"
            clearsLoan = false
            scheduleVersion = 1
            journalEntryId = uuidV7()
            reversesMovementId = uuidV7()
            createdAt = OffsetDateTime.now()
            insert()
        }
    }

    private companion object {
        val START: LocalDate = LocalDate.of(2026, 1, 1)
    }
}

/** The proof of the principal. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanPrincipalProofContractTests(
    private val provider: LoanPrincipalProof,
    snapshots: ProofSnapshot,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : LoanProofContract(snapshots, database, transactionManager) {
    override val kind = ControlSubledgerKind.LOAN_PRINCIPAL

    override fun provider(): SubledgerProofProvider = provider

    override fun parts(
        amount: BigDecimal,
        noise: BigDecimal,
    ) = LoanParts(principal = amount, interest = noise)
}

/** The proof of the interest. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanInterestProofContractTests(
    private val provider: LoanInterestProof,
    snapshots: ProofSnapshot,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : LoanProofContract(snapshots, database, transactionManager) {
    override val kind = ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE

    override fun provider(): SubledgerProofProvider = provider

    override fun parts(
        amount: BigDecimal,
        noise: BigDecimal,
    ) = LoanParts(principal = noise, interest = amount)
}
