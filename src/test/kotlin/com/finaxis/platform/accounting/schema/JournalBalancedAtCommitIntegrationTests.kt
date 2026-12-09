package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `V46` (#361, ADR 0047): the deferred constraint trigger `trg_journal_entry_balanced` holds every
 * new journal to its lines when the transaction commits. The attack suite
 * ([JournalIntegrityAttackTests]) proves the refusals scenario by scenario; this class pins what
 * only the catalogue and the migration text can show - the trigger's shape, the function's
 * privileges, the refusal's wording - and the migration's pre-install predicate, which ran once
 * against an empty database and so is asserted here against planted violations.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalBalancedAtCommitIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val owner = database.ownerDsl
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `the check is a deferred, enabled constraint trigger on journal_entry inserts only`() {
        // Asserted from the catalogue, because a non-deferred version fails every journal at its
        // header's own statement, and an INSERT OR UPDATE version would also fire on the owner's
        // repairs; neither difference is visible from a journal that commits.
        val row =
            dsl.fetchSingle(
                """
                SELECT t.tgconstraint <> 0, t.tgdeferrable, t.tginitdeferred, t.tgenabled::text,
                       pg_catalog.pg_get_triggerdef(t.oid), p.prosecdef,
                       pg_catalog.array_to_string(p.proconfig, ',')
                FROM pg_catalog.pg_trigger t
                JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
                WHERE t.tgrelid = 'public.journal_entry'::regclass
                  AND t.tgname = '$TRIGGER'
                """.trimIndent(),
            )
        assertEquals(true, row.get(0, Boolean::class.java), "a constraint trigger, so deferrable")
        assertEquals(true, row.get(1, Boolean::class.java), "DEFERRABLE")
        assertEquals(true, row.get(2, Boolean::class.java), "INITIALLY DEFERRED")
        assertEquals("O", row.get(3, String::class.java), "enabled in the origin role")
        val definition = row.get(4, String::class.java)
        assertTrue("AFTER INSERT ON public.journal_entry" in definition, definition)
        assertTrue("FOR EACH ROW" in definition, definition)
        assertEquals(false, row.get(5, Boolean::class.java), "SECURITY INVOKER, never DEFINER")
        assertEquals(
            "search_path=pg_catalog, public, pg_temp",
            row.get(6, String::class.java),
            "a pinned search path, so platform_runtime can never shadow what it calls",
        )
    }

    @Test
    fun `the refusal names the journal and no amount, as a check_violation`() {
        val tenant = fixture.createTenant("balanced-refusal")
        var journalId: UUID? = null
        val failure =
            assertFailsWith<DataIntegrityViolationException> {
                fixture.inTransaction { journal ->
                    val id = journal.insertJournalEntry(tenant, totalDebit = ODD, totalCredit = ODD)
                    journalId = id
                    journal.insertBalancedLines(tenant, id)
                }
            }
        val cause = failure.mostSpecificCause
        assertEquals("23514", (cause as? SQLException)?.sqlState, "check_violation: $cause")
        val message = cause.message.orEmpty()
        assertTrue("journal_entry $journalId does not agree with its lines" in message, message)
        assertTrue(ODD.toPlainString() !in message, "an amount never leaves in the message")
        assertEquals(
            0,
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId)),
            "the whole transaction, header and lines, rolled back",
        )
    }

    @Test
    fun `the migration's pre-install check finds what the trigger would refuse, and only that`() {
        // CREATE TRIGGER does not judge the rows already present, so V46 proves the ledger first.
        // That block ran once, against an empty database; its predicate - read from the migration
        // itself, so the two cannot drift - is asserted here against violations planted inside a
        // transaction that never commits, with every trigger skipped.
        val tenant = fixture.createTenant("balanced-pre-install")
        val sound = fixture.insertBalancedJournal(tenant)

        rolledBackAsOwner { on, planter ->
            val drift = planter.insertJournalEntry(tenant, totalDebit = ODD, totalCredit = ODD)
            planter.insertBalancedLines(tenant, drift)
            val underCount = planter.insertJournalEntry(tenant)
            planter.insertJournalLine(tenant, underCount, lineNumber = 1)
            val empty = planter.insertJournalEntry(tenant)

            assertEquals(
                setOf(drift, underCount, empty),
                preInstallViolations(tenant, on).toSet(),
                "the predicate names every journal the trigger would refuse at commit",
            )
            assertTrue(sound !in preInstallViolations(tenant, on))
        }
    }

    /** Runs [block] as the owner with triggers skipped, then rolls the transaction back. */
    private fun rolledBackAsOwner(block: (DSLContext, JournalSchemaFixture) -> Unit) {
        assertFailsWith<RolledBack> {
            owner.transaction { configuration ->
                val planter = configuration.dsl()
                planter.execute("SET LOCAL session_replication_role = replica")
                block(planter, JournalSchemaFixture(planter))
                throw RolledBack()
            }
        }
    }

    /** `V46`'s pre-install predicate, verbatim, narrowed to [tenant] around it. */
    private fun preInstallViolations(
        tenant: Tenant,
        on: DSLContext,
    ): List<UUID> =
        on
            .fetch(
                "SELECT entry.id $PRE_INSTALL_FROM_WHERE) AND entry.organisation_id = ?",
                tenant.organisationId,
            ).map { it.get(0, UUID::class.java) }

    private class RolledBack : RuntimeException()

    private companion object {
        const val TRIGGER = "trg_journal_entry_balanced"

        /** A header total no balanced fixture line sums to. */
        val ODD: BigDecimal = BigDecimal("123.450000")

        /**
         * The FROM and WHERE of `V46`'s first `DO` block, cut from the migration file at run time
         * and opened with a parenthesis so a tenant filter can follow it.
         */
        val PRE_INSTALL_FROM_WHERE: String =
            run {
                val migration =
                    checkNotNull(
                        JournalBalancedAtCommitIntegrationTests::class.java.getResource(
                            "/db/migration/V46__accounting_journal_entry_balanced_at_commit.sql",
                        ),
                    ).readText()
                val from = migration.indexOf("FROM public.journal_entry entry")
                val orderBy = migration.indexOf("ORDER BY entry.id", from)
                check(from >= 0 && orderBy > from) { "V46's pre-install predicate moved" }
                migration
                    .substring(from, orderBy)
                    .replaceFirst("WHERE lines.present", "WHERE (lines.present")
            }
    }
}
