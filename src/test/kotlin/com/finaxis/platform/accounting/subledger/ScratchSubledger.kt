package com.finaxis.platform.accounting.subledger

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.accounting.application.reconciliation.ProofSnapshot
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * A product module's subsidiary ledger, as the conformance suite for [SubledgerProofProvider] needs
 * one: rows in a table of its own, written on connections of their own and read on connections of
 * their own, which is exactly the shape that makes snapshot adoption a real obligation (#362).
 *
 * The table is in a schema of its own, so no test that inspects the application's `public` schema
 * ever sees it, and it is created by the suite rather than by a migration: no product module
 * exists, and the ledger of a module that does not exist is not the platform's schema.
 */
class ScratchSubledger(
    private val dataSource: DataSource,
    transactionManager: PlatformTransactionManager,
    /**
     * The schema owner's connection, which creates the scratch schema and grants the application
     * role what it uses of it, as a product module's own migration would: the application role
     * may not create a schema (`V42`).
     */
    owner: DataSource,
) {
    private val jdbc = JdbcTemplate(dataSource)
    private val independent =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    init {
        val ownerJdbc = JdbcTemplate(owner)
        ownerJdbc.execute("CREATE SCHEMA IF NOT EXISTS conformance_subledger")
        ownerJdbc.execute(
            """
            CREATE TABLE IF NOT EXISTS conformance_subledger.movement (
                id UUID PRIMARY KEY DEFAULT uuidv7(),
                organisation_id UUID NOT NULL,
                branch_id UUID,
                posting_date DATE NOT NULL,
                signed_amount NUMERIC(23, 6) NOT NULL,
                currency_code CHAR(3) NOT NULL DEFAULT 'KES'
            )
            """.trimIndent(),
        )
        ownerJdbc.execute(
            "ALTER TABLE conformance_subledger.movement " +
                "ADD COLUMN IF NOT EXISTS currency_code CHAR(3) NOT NULL DEFAULT 'KES'",
        )
        ownerJdbc.execute(
            "GRANT USAGE ON SCHEMA conformance_subledger TO ${SharedTestContainers.APP_ROLE}",
        )
        ownerJdbc.execute(
            "GRANT SELECT, INSERT ON conformance_subledger.movement " +
                "TO ${SharedTestContainers.APP_ROLE}",
        )
    }

    /** Records one movement and commits it, on a connection of its own, before returning. */
    fun record(
        organisationId: UUID,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String = "KES",
    ) {
        independent.executeWithoutResult {
            jdbc.update(
                "INSERT INTO conformance_subledger.movement " +
                    "(organisation_id, branch_id, posting_date, signed_amount, currency_code) " +
                    "VALUES (?, ?, ?, ?, ?)",
                organisationId,
                branchId,
                postingDate,
                signedAmount,
                currencyCode,
            )
        }
    }

    /**
     * The aggregate of [query]'s scope, read on a connection of its own, or null with no movements.
     *
     * With [adoptSnapshot] the connection first adopts [SubledgerProofQuery.snapshotId], which is
     * what the port requires of a provider that does not read on accounting's own connection.
     * Without it the read sees the newest committed state. The other two parameters are defects a
     * meta-test plants: [nullMeansEveryBranch] false reads a null branch as head office, and
     * [debitsPositive] false reports credits as positive, and [filtersCurrency] false sums every
     * currency as if it were the one asked for.
     */
    fun read(
        query: SubledgerProofQuery,
        adoptSnapshot: Boolean = true,
        nullMeansEveryBranch: Boolean = true,
        debitsPositive: Boolean = true,
        filtersCurrency: Boolean = true,
    ): SubledgerAggregate? =
        dataSource.connection.use { connection ->
            if (adoptSnapshot) {
                adopt(connection, query.snapshotId)
            }
            val aggregate =
                aggregateOf(
                    connection,
                    query,
                    nullMeansEveryBranch,
                    debitsPositive,
                    filtersCurrency,
                )
            if (adoptSnapshot) {
                connection.commit()
            }
            aggregate
        }

    /** Begins a `REPEATABLE READ` transaction on [connection] that reads [snapshotId]. */
    private fun adopt(
        connection: Connection,
        snapshotId: String,
    ) {
        // A literal, because SET TRANSACTION SNAPSHOT takes no bind parameter: so the identity is
        // checked to be what pg_export_snapshot() yields, and nothing else.
        require(SNAPSHOT_ID.matches(snapshotId)) { "not a snapshot identity" }
        connection.autoCommit = false
        connection.createStatement().use {
            it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            it.execute("SET TRANSACTION SNAPSHOT '$snapshotId'")
        }
    }

    private fun aggregateOf(
        connection: Connection,
        query: SubledgerProofQuery,
        nullMeansEveryBranch: Boolean,
        debitsPositive: Boolean,
        filtersCurrency: Boolean,
    ): SubledgerAggregate? {
        val branchPredicate =
            when {
                query.branchId != null -> "AND branch_id = ?"
                nullMeansEveryBranch -> ""
                else -> "AND branch_id IS NULL"
            }
        val currencyPredicate = if (filtersCurrency) "AND currency_code = ?" else ""
        return connection
            .prepareStatement(
                "SELECT COALESCE(SUM(signed_amount), 0), COUNT(*) " +
                    "FROM conformance_subledger.movement " +
                    "WHERE organisation_id = ? AND posting_date <= ? " +
                    "$currencyPredicate $branchPredicate",
            ).use { statement ->
                statement.setObject(1, query.organisationId)
                statement.setObject(2, query.asOfDate)
                var next = 3
                if (filtersCurrency) {
                    statement.setString(next++, query.currencyCode)
                }
                query.branchId?.let { statement.setObject(next, it) }
                statement.executeQuery().use { result ->
                    result.next()
                    val sum = result.getBigDecimal(1)
                    val count = result.getLong(2)
                    SubledgerAggregate(
                        if (debitsPositive) sum else sum.negate(),
                        query.currencyCode,
                        count,
                    ).takeIf { count > 0 }
                }
            }
    }

    private companion object {
        val SNAPSHOT_ID = Regex("[0-9A-Fa-f]+(-[0-9A-Fa-f]+)+")
    }
}

/** A [SubledgerProofProvider] over a [ScratchSubledger], optionally with one planted defect. */
class ScratchProofProvider(
    private val subledger: ScratchSubledger,
    private val defect: Defect = Defect.NONE,
) : SubledgerProofProvider {
    /** The defects the suite's meta-test proves it catches. */
    enum class Defect {
        /** A correct provider. */
        NONE,

        /** Reads on its own connection and never adopts the snapshot accounting exported. */
        IGNORES_SNAPSHOT,

        /** Reads a null branch as head office rather than as every branch. */
        NULL_MEANS_HEAD_OFFICE,

        /** Reports in the opposite sign: debits negative, credits positive. */
        CREDITS_POSITIVE,

        /** Sums every currency it holds as though it were the one asked for. */
        IGNORES_CURRENCY,
    }

    override val providerName = "scratch-proof"

    override fun supports(kind: ControlSubledgerKind) =
        kind == ControlSubledgerKind.SAVINGS_DEPOSITS

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? =
        subledger.read(
            query,
            adoptSnapshot = defect != Defect.IGNORES_SNAPSHOT,
            nullMeansEveryBranch = defect != Defect.NULL_MEANS_HEAD_OFFICE,
            debitsPositive = defect != Defect.CREDITS_POSITIVE,
            filtersCurrency = defect != Defect.IGNORES_CURRENCY,
        )
}

// Abstract on purpose: a concrete class would be run by JUnit on its own.

/** The suite wired to a [ScratchProofProvider]: what a test, or a meta-test, extends or builds. */
@Suppress("AbstractClassCanBeConcreteClass")
abstract class ScratchProofContract(
    private val subledger: ScratchSubledger,
    transactionManager: PlatformTransactionManager,
    private val snapshots: ProofSnapshot,
    defect: ScratchProofProvider.Defect,
) : SubledgerProofContract() {
    private val provider = ScratchProofProvider(subledger, defect)
    private val proofTransactions =
        TransactionTemplate(transactionManager).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }

    override fun provider(): SubledgerProofProvider = provider

    override val kind = ControlSubledgerKind.SAVINGS_DEPOSITS

    override fun newScope() = ProofScope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())

    override fun record(
        scope: ProofScope,
        branchId: UUID?,
        postingDate: LocalDate,
        signedAmount: BigDecimal,
        currencyCode: String,
    ) = subledger.record(scope.organisationId, branchId, postingDate, signedAmount, currencyCode)

    override fun <T> inProofTransaction(block: (snapshotId: String) -> T): T =
        // Boxed, because an answer of null (a scope with no positions) is a legitimate result and
        // TransactionTemplate.execute cannot tell it from a transaction that produced nothing.
        requireNotNull(
            proofTransactions.execute { Box(block(snapshots.currentSnapshotId())) },
        ) {
            "a proof transaction yields a box"
        }.value

    private class Box<T>(
        val value: T,
    )
}
