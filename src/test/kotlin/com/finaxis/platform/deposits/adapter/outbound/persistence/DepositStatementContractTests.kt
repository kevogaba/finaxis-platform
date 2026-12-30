package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.subledger.SubledgerStatementContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/** Each family of deposits states a position as every sub-ledger must (#594, ADR 0068 D2). */
abstract class DepositStatementContract(
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerStatementContract() {
    /** The family's code and the other's. */
    protected abstract val families: Pair<String, String>

    /** The control account the family's positions are of. */
    protected abstract val kind: ControlSubledgerKind

    private val reads =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun <T> statementRead(block: () -> T): T =
        checkNotNull(reads.execute { runCatching(block) }).getOrThrow()

    override fun newPosition(): SubledgerPosition = positionOf(families.first)

    /** One transaction each: two movements of one day are told apart by when they were written. */
    override fun record(
        position: SubledgerPosition,
        movements: List<SeededMovement>,
    ) = movements.forEach { movement ->
        asOwner { owner ->
            val account =
                owner.fetchSingle(
                    DEPOSIT_ACCOUNT,
                    DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(position.organisationId),
                )
            owner.plantMovement(
                PlantedDeposit(
                    position.organisationId,
                    account.branchId!!,
                    account.depositFamily!!,
                ),
                account.id!!,
                movement.postingDate,
                movement.signedAmount.negate(),
            )
        }
    }

    @Test
    fun `what is not an account of this family, tenant and branch has nothing to state`() {
        val ours = newPosition()
        val theirs = positionOf(families.second)
        val ten = listOf(SeededMovement(DAY_1, DAY_1, BigDecimal("-10")))
        record(ours, ten)
        record(theirs, ten)

        listOf(theirs, ours.copy(reference = "M-NONE"), ours.copy(organisationId = uuidV7()))
            .forEach { nothing(it, null) }
        nothing(ours, uuidV7())
    }

    private fun nothing(
        position: SubledgerPosition,
        branch: UUID?,
    ) = assertEquals(
        0,
        BigDecimal.ZERO.compareTo(provider().openingBalanceAt(position, branch, DAY_5)),
    )

    private fun positionOf(family: String): SubledgerPosition {
        val planted = PlantedDeposit(uuidV7(), uuidV7(), family)
        val number =
            asOwner { owner ->
                val account = owner.plantAccount(planted, "KES")
                owner
                    .fetchSingle(DEPOSIT_ACCOUNT, DEPOSIT_ACCOUNT.ID.eq(account))
                    .accountNumber!!
            }
        return SubledgerPosition(planted.organisation, "deposits", kind, number)
    }

    private fun <T : Any> asOwner(write: (DSLContext) -> T): T =
        database.ownerDsl.transactionResult { transaction ->
            val owner = transaction.dsl()
            owner.execute("SET LOCAL session_replication_role = replica")
            write(owner)
        }
}

/** The statements of the non-withdrawable deposits. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BosaDepositStatementContractTests(
    private val provider: BosaDepositStatements,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : DepositStatementContract(database, transactionManager) {
    override val families = "BOSA" to "FOSA"
    override val kind = ControlSubledgerKind.MEMBER_DEPOSITS

    override fun provider(): SubledgerStatementProvider = provider
}

/** The statements of the withdrawable savings. */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SavingsDepositStatementContractTests(
    private val provider: SavingsDepositStatements,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : DepositStatementContract(database, transactionManager) {
    override val families = "FOSA" to "BOSA"
    override val kind = ControlSubledgerKind.SAVINGS_DEPOSITS

    override fun provider(): SubledgerStatementProvider = provider
}
