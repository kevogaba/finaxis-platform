package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.fail

/**
 * `V42`'s ledger privileges, proved on the application's own connection (issue #359).
 *
 * The application connects as a non-owner role. Every statement here goes through the context's
 * own [DSLContext], so it runs as exactly that role: an `UPDATE`, `DELETE` or `TRUNCATE` of a
 * committed journal row is refused by PostgreSQL itself with SQLSTATE `42501`
 * (`insufficient_privilege`), and `posting_request`'s identity columns cannot be rewritten. Each
 * attempt runs in a transaction that is rolled back whatever happens, so a regression that let one
 * through would not leave a wiped table behind for the next test.
 *
 * It also re-proves the PostgreSQL facts the migration's scope rests on: a locking read needs
 * `UPDATE` (so the REVOKE is confined to tables nothing row-locks, and the column-level grant on
 * `posting_request` keeps its `FOR UPDATE` working), and no REVOKE binds the table owner (so the
 * application must never connect as it).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LedgerPrivilegeIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `the application role cannot update, delete or truncate a journal line`() {
        val journalId = committedJournal("privilege-line")

        assertRefused("UPDATE journal_line") {
            dsl
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.NARRATIVE, REWRITTEN)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .execute()
        }
        assertRefused("DELETE FROM journal_line") {
            dsl
                .deleteFrom(
                    JOURNAL_LINE,
                ).where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .execute()
        }
        assertRefused("TRUNCATE journal_line") { dsl.execute("TRUNCATE journal_line") }
    }

    @Test
    fun `the application role cannot update, delete or truncate a journal header`() {
        val journalId = committedJournal("privilege-entry")

        assertRefused("UPDATE journal_entry") {
            dsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.ENTRY_NUMBER, JOURNAL_ENTRY.ENTRY_NUMBER.plus(ENTRY_SHIFT))
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertRefused("DELETE FROM journal_entry") {
            dsl.deleteFrom(JOURNAL_ENTRY).where(JOURNAL_ENTRY.ID.eq(journalId)).execute()
        }
        assertRefused("TRUNCATE journal_entry") { dsl.execute("TRUNCATE journal_entry CASCADE") }
    }

    @Test
    fun `the application role cannot rewrite a posting request's identity`() {
        val tenant = fixture.createTenant("privilege-request")
        val requestId = transactions.execute { fixture.insertPostingRequest(tenant.organisationId) }

        assertRefused("UPDATE posting_request.source_reference") {
            dsl
                .update(POSTING_REQUEST)
                .set(POSTING_REQUEST.SOURCE_REFERENCE, "rewritten")
                .where(POSTING_REQUEST.ID.eq(requestId))
                .execute()
        }
        assertRefused("UPDATE posting_request.request_fingerprint") {
            dsl
                .update(POSTING_REQUEST)
                .set(POSTING_REQUEST.REQUEST_FINGERPRINT, "f".repeat(FINGERPRINT_LENGTH))
                .where(POSTING_REQUEST.ID.eq(requestId))
                .execute()
        }
        assertRefused("DELETE FROM posting_request") {
            dsl.deleteFrom(POSTING_REQUEST).where(POSTING_REQUEST.ID.eq(requestId)).execute()
        }
    }

    @Test
    fun `a locking read needs UPDATE, so the ledger cannot be row-locked but its parents can`() {
        val tenant = fixture.createTenant("privilege-lock")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }!!
        val requestId =
            dsl
                .select(JOURNAL_ENTRY.POSTING_REQUEST_ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .fetchOne(JOURNAL_ENTRY.POSTING_REQUEST_ID)!!

        assertRefused("SELECT journal_line FOR KEY SHARE") {
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .forKeyShare()
                .fetch()
        }
        transactions.executeWithoutResult { status ->
            status.setRollbackOnly()
            assertEquals(
                1,
                dsl
                    .selectFrom(GL_ACCOUNT)
                    .where(GL_ACCOUNT.ID.eq(tenant.debitAccountId))
                    .forUpdate()
                    .fetch()
                    .size,
                "gl_account keeps UPDATE, so the engine's row lock on it still works",
            )
            assertEquals(
                1,
                dsl
                    .selectFrom(POSTING_REQUEST)
                    .where(POSTING_REQUEST.ID.eq(requestId))
                    .forUpdate()
                    .fetch()
                    .size,
                "posting_request's column-level UPDATE is enough for its FOR UPDATE claim",
            )
            assertEquals(
                1,
                dsl
                    .update(POSTING_REQUEST)
                    .set(POSTING_REQUEST.ROW_VERSION, POSTING_REQUEST.ROW_VERSION.plus(1))
                    .where(POSTING_REQUEST.ID.eq(requestId))
                    .execute(),
                "a column markPosted writes stays updatable",
            )
        }
    }

    @Test
    fun `no REVOKE binds the owner, which is why the application must not connect as it`() {
        val journalId = committedJournal("privilege-owner")

        var rewritten = 0
        // Thrown to roll the owner's transaction back: the rewrite is proved, never kept.
        runCatching {
            database.ownerDsl.transaction { configuration ->
                rewritten =
                    configuration
                        .dsl()
                        .update(JOURNAL_LINE)
                        .set(JOURNAL_LINE.NARRATIVE, REWRITTEN)
                        .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                        .execute()
                throw RolledBack()
            }
        }.onFailure { if (it !is RolledBack) throw it }
        assertEquals(
            LINES_PER_JOURNAL,
            rewritten,
            "the owner rewrites journal lines whatever V42 revokes",
        )
    }

    private class RolledBack : RuntimeException()

    @Test
    fun `the application role cannot create anything in public, the owner's search_path`() {
        // The review's escalation: an overload planted in public beats pg_catalog's coercible
        // match and runs with the rights of whoever calls it unqualified - Flyway, as the owner.
        assertRefused("CREATE FUNCTION public.lower(varchar)") {
            dsl.execute(plantedLower("public", NO_SUCH_JOURNAL))
        }
        assertRefused("CREATE TABLE public") {
            dsl.execute("CREATE TABLE public.planted_by_application (id int)")
        }
    }

    @Test
    fun `an overload the application plants in its own schema is never what the owner calls`() {
        // platform_runtime is the one schema the application role may create in (for the
        // starters' tables), and no owner search_path names it, so the same overload planted
        // there is inert for the owner: its unqualified lower() still resolves to pg_catalog.
        //
        // The statement casts to varchar on purpose. `source_reference` is TEXT, which
        // pg_catalog.lower(text) matches exactly, so an overload for varchar would lose whatever
        // the search path said and the assertion below could never fail (the version of this test
        // that shipped first). Cast, the planted overload is the exact match, and it wins
        // wherever its schema is searched: the control proves that, on the owner's connection.
        val journalId = committedJournal("privilege-search-path")
        val tenantRequest =
            dsl
                .select(POSTING_REQUEST.ID, POSTING_REQUEST.SOURCE_REFERENCE)
                .from(POSTING_REQUEST)
                .join(JOURNAL_ENTRY)
                .on(JOURNAL_ENTRY.POSTING_REQUEST_ID.eq(POSTING_REQUEST.ID))
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .fetchOne()!!
        dsl.execute(plantedLower("platform_runtime", journalId))
        try {
            assertEquals(
                "pwned",
                ownerLowerWithSearchPath("platform_runtime, public", tenantRequest.value1()!!),
                "control: the planted overload does win when its schema is on the owner's path",
            )
            assertEquals(
                0,
                dsl.fetchCount(
                    JOURNAL_LINE,
                    JOURNAL_LINE.JOURNAL_ENTRY_ID
                        .eq(journalId)
                        .and(JOURNAL_LINE.NARRATIVE.eq(REWRITTEN)),
                ),
                "the control ran inside a transaction that was rolled back",
            )

            val lowered =
                database.ownerDsl.fetchValue(LOWER_AS_VARCHAR, tenantRequest.value1())
            assertEquals(tenantRequest.value2()!!.lowercase(), lowered, "pg_catalog.lower ran")
            assertEquals(
                0,
                dsl.fetchCount(
                    JOURNAL_LINE,
                    JOURNAL_LINE.JOURNAL_ENTRY_ID
                        .eq(journalId)
                        .and(JOURNAL_LINE.NARRATIVE.eq(REWRITTEN)),
                ),
                "the planted body never ran with the owner's rights",
            )
        } finally {
            dsl.execute("DROP FUNCTION platform_runtime.lower(varchar)")
        }
    }

    /**
     * [LOWER_AS_VARCHAR] on an owner connection whose search_path is [searchPath], in a
     * transaction that is rolled back (the planted body rewrites the journal's lines).
     */
    private fun ownerLowerWithSearchPath(
        searchPath: String,
        postingRequestId: UUID,
    ): String? {
        var result: String? = null
        runCatching {
            database.ownerDsl.transaction { configuration ->
                val owner = configuration.dsl()
                owner.execute("SET LOCAL search_path = $searchPath")
                result = owner.fetchValue(LOWER_AS_VARCHAR, postingRequestId)?.toString()
                throw RolledBack()
            }
        }.onFailure { if (it !is RolledBack) throw it }
        return result
    }

    private fun plantedLower(
        schema: String,
        journalId: UUID,
    ) = "CREATE FUNCTION $schema.lower(varchar) RETURNS text LANGUAGE sql AS " +
        "\$\$ UPDATE public.journal_line SET narrative = '$REWRITTEN' " +
        "WHERE journal_entry_id = '$journalId' RETURNING 'pwned'::text \$\$"

    private fun committedJournal(label: String) =
        transactions.execute { fixture.insertBalancedJournal(fixture.createTenant(label)) }!!

    /**
     * Runs [attack] in a transaction that is always rolled back and asserts PostgreSQL refused it
     * for want of a privilege, not for any other reason (a constraint, a missing row).
     */
    private fun assertRefused(
        what: String,
        attack: () -> Unit,
    ) {
        val failure =
            runCatching {
                transactions.executeWithoutResult { status ->
                    status.setRollbackOnly()
                    attack()
                }
            }.exceptionOrNull() ?: fail("$what succeeded as the application role")
        val sqlState =
            generateSequence(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .firstNotNullOfOrNull { it.sqlState }
        assertNotNull(sqlState, "$what failed without a SQLSTATE: $failure")
        assertEquals(INSUFFICIENT_PRIVILEGE, sqlState, "$what must be refused by privilege")
    }

    private companion object {
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val LOWER_AS_VARCHAR =
            "SELECT lower(source_reference::varchar) FROM posting_request WHERE id = ?"
        const val LINES_PER_JOURNAL = 2
        val NO_SUCH_JOURNAL: UUID = UUID(0, 0)

        // A column no constraint ties to the header: the owner's rewrite of a line must pass V50's
        // CHECK and key, which a shifted line number no longer does.
        const val REWRITTEN = "rewritten by the owner"
        const val ENTRY_SHIFT = 1_000_000L
        const val FINGERPRINT_LENGTH = 64
    }
}
