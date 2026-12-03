package com.finaxis.platform.accounting.support

import javax.sql.DataSource

/**
 * A failure planted in the database so that one transaction fails **at `COMMIT`**, after every
 * statement it ran has succeeded.
 *
 * It exists for the atomicity proofs (RUL-07). The earlier proof of the manual-journal approval
 * refused the approval at its first step, a closed period, before any row existed, so nothing was
 * on either side of the refusal that could disagree: a defect that wrote the status, the transition
 * log or the audit row in a transaction of its own would have passed it. A deferred constraint
 * trigger fails the commit instead. Everything the operation wrote has been written, and the only
 * thing that can leave a row behind is a write that does not belong to the transaction that fails.
 *
 * The trigger is a **test fixture planted by the table owner** and removed again by [close]; the
 * repository's migrations still hold the one trigger ADR 0024 admits. It fires for the rows its
 * [install] predicate names and no others, and the exception carries [MARKER], so a caller can
 * assert that the failure it saw is this one and not an earlier, unrelated refusal.
 */
internal class InjectedCommitFailure private constructor(
    private val owner: DataSource,
    private val table: String,
) : AutoCloseable {
    override fun close() {
        owner.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("DROP TRIGGER IF EXISTS $TRIGGER ON $table")
                statement.execute("DROP FUNCTION IF EXISTS $FUNCTION()")
            }
        }
    }

    companion object {
        /** Carried by the planted exception, and found in the failure's cause chain. */
        const val MARKER = "injected commit-time failure"

        private const val TRIGGER = "zz_injected_commit_failure"
        private const val FUNCTION = "zz_injected_commit_failure_fn"

        /**
         * Makes every transaction that inserts a [table] row matching [whenSql] (a boolean
         * expression over `NEW`) fail when it commits.
         *
         * [owner] must connect as the role that owns [table]: the application's own role cannot
         * create a function or a trigger, by design.
         */
        fun install(
            owner: DataSource,
            table: String,
            whenSql: String,
        ): InjectedCommitFailure {
            owner.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "CREATE OR REPLACE FUNCTION $FUNCTION() RETURNS trigger " +
                            "LANGUAGE plpgsql AS \$body\$ " +
                            "BEGIN RAISE EXCEPTION '$MARKER'; END \$body\$",
                    )
                    statement.execute(
                        "CREATE CONSTRAINT TRIGGER $TRIGGER AFTER INSERT ON $table " +
                            "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN ($whenSql) " +
                            "EXECUTE FUNCTION $FUNCTION()",
                    )
                }
            }
            return InjectedCommitFailure(owner, table)
        }
    }
}
