package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerPosition
import com.finaxis.platform.accounting.SubledgerStatementProvider
import com.finaxis.platform.accounting.subledger.SubledgerStatementContract
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import kotlin.test.assertEquals

/** The share sub-ledger states a position as every sub-ledger must (#439). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareStatementContractTests(
    private val provider: JooqShareStatements,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) : SubledgerStatementContract() {
    private val reads =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun <T> statementRead(block: () -> T): T =
        checkNotNull(reads.execute { runCatching(block) }).getOrThrow()

    override fun provider(): SubledgerStatementProvider = provider

    override fun newPosition(): SubledgerPosition {
        val organisation = uuidV7()
        val number =
            database.ownerDsl.transactionResult { transaction ->
                val owner = transaction.dsl()
                owner.execute("SET LOCAL session_replication_role = replica")
                val account = owner.plantAccount(organisation, uuidV7(), "KES")
                owner
                    .select(SHARE_ACCOUNT.ACCOUNT_NUMBER)
                    .from(SHARE_ACCOUNT)
                    .where(SHARE_ACCOUNT.ID.eq(account))
                    .fetchSingle()
                    .value1()!!
            }
        return SubledgerPosition(
            organisation,
            "shares",
            ControlSubledgerKind.SHARE_CAPITAL,
            number,
        )
    }

    /** One transaction each: two movements of one day are told apart by when they were written. */
    override fun record(
        position: SubledgerPosition,
        movements: List<SeededMovement>,
    ) = movements.forEach { movement ->
        database.ownerDsl.transaction { transaction ->
            val owner = transaction.dsl()
            owner.execute("SET LOCAL session_replication_role = replica")
            val account =
                owner
                    .select(SHARE_ACCOUNT.ID)
                    .from(SHARE_ACCOUNT)
                    .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(position.organisationId))
                    .and(SHARE_ACCOUNT.ACCOUNT_NUMBER.eq(position.reference))
                    .fetchSingle()
                    .value1()!!
            owner.plantMovement(
                position.organisationId,
                account,
                movement.postingDate,
                movement.signedAmount.negate(),
            )
        }
    }

    @Test
    fun `an unknown account, another tenant's and another branch's have nothing to state`() {
        val position = newPosition()
        record(position, listOf(SeededMovement(DAY_1, DAY_1, BigDecimal("-10"))))

        listOf(
            position.copy(reference = "M-NONE"),
            position.copy(organisationId = uuidV7()),
        ).forEach {
            assertEquals(0, BigDecimal.ZERO.compareTo(provider.openingBalanceAt(it, null, DAY_5)))
        }
        assertEquals(
            0,
            BigDecimal.ZERO.compareTo(provider.openingBalanceAt(position, uuidV7(), DAY_5)),
        )
    }
}
