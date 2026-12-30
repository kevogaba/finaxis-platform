package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.subledger.SubledgerStatementContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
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
import kotlin.test.assertEquals

/** The principal of a loan is stated as every sub-ledger must (#618, ADR 0069 N17). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LoanStatementContractTests(
    private val provider: LoanStatements,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerStatementContract() {
    private val reads =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun provider(): SubledgerStatementProvider = provider

    override fun <T> statementRead(block: () -> T): T =
        checkNotNull(reads.execute { runCatching(block) }).getOrThrow()

    override fun newPosition(): SubledgerPosition {
        val organisation = uuidV7()
        asOwner { it.plantLoan(organisation, "ACTIVE") }
        return SubledgerPosition(
            organisation,
            "lending",
            ControlSubledgerKind.LOAN_PRINCIPAL,
            NUMBER,
        )
    }

    /** One transaction each: two movements of one day are told apart by when they were written. */
    override fun record(
        position: SubledgerPosition,
        movements: List<SeededMovement>,
    ) = movements.forEach { movement ->
        asOwner {
            val loan =
                it.fetchSingle(
                    LOAN_ACCOUNT,
                    LOAN_ACCOUNT.ORGANISATION_ID.eq(position.organisationId),
                    LOAN_ACCOUNT.STATUS.eq("ACTIVE"),
                )
            it.plantMovement(loan, movement.postingDate, movement.signedAmount)
        }
    }

    @Test
    fun `what is not a loan of this tenant and branch has nothing to state`() {
        val ours = newPosition()
        record(ours, listOf(SeededMovement(DAY_1, DAY_1, BigDecimal.TEN)))

        assertOpening("10", ours)
        listOf(ours.copy(reference = "OLD-2"), ours.copy(organisationId = uuidV7()))
            .forEach { assertOpening("0", it) }
        assertOpening("0", ours, branch = uuidV7())
    }

    @Test
    fun `a cancelled loan under the same number is no part of the statement`() {
        val ours = newPosition()
        asOwner {
            val cancelled = it.plantLoan(ours.organisationId, "CANCELLED")
            it.plantMovement(cancelled, DAY_1, BigDecimal("99"))
        }
        record(ours, listOf(SeededMovement(DAY_1, DAY_1, BigDecimal.TEN)))

        assertOpening("10", ours)
    }

    private fun assertOpening(
        expected: String,
        position: SubledgerPosition,
        branch: UUID? = null,
    ) = assertEquals(
        0,
        BigDecimal(expected).compareTo(provider.openingBalanceAt(position, branch, DAY_5)),
    )

    private fun DSLContext.plantLoan(
        organisation: UUID,
        state: String,
    ): LoanAccountRecord =
        newRecord(LOAN_ACCOUNT).apply {
            organisationId = organisation
            loanNumber = NUMBER
            memberId = uuidV7()
            branchId = uuidV7()
            loanProductVersionId = uuidV7()
            currencyCode = "KES"
            annualRate = BigDecimal.TEN
            approvedPrincipal = BigDecimal.TEN
            instalments = 1
            scheduleVersion = 1
            status = state
            disbursedOn = DAY_1
            maturesOn = DAY_5
            closedOn = DAY_5.takeIf { state == "CANCELLED" }
            createdAt = OffsetDateTime.now()
            updatedAt = OffsetDateTime.now()
            insert()
        }

    /** An undoing, because it alone may have any sign; its interest is no part of a statement. */
    private fun DSLContext.plantMovement(
        loan: LoanAccountRecord,
        date: LocalDate,
        amount: BigDecimal,
    ) {
        newRecord(LOAN_MOVEMENT).apply {
            organisationId = loan.organisationId
            loanAccountId = loan.id
            movementType = "REVERSAL"
            principal = amount
            interest = BigDecimal("77")
            fees = BigDecimal.ZERO
            penalty = BigDecimal.ZERO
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

    /** With the foreign keys off: a statement reads a loan and its movements only. */
    private fun asOwner(write: (DSLContext) -> Unit) =
        database.ownerDsl.transaction { transaction ->
            val owner = transaction.dsl()
            owner.execute("SET LOCAL session_replication_role = replica")
            write(owner)
        }

    private companion object {
        const val NUMBER = "OLD-1"
    }
}
