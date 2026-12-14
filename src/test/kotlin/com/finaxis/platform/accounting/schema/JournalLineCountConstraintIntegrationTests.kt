package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.JournalReversalFixture
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `V50`'s declarative line-count key, which replaced `V13`'s append-guard trigger (#419, ADR 0052),
 * proved against PostgreSQL.
 *
 * `journal_line.entry_line_count` copies the header's `line_count`,
 * `fk_journal_line_entry_agreement` holds the copy equal to it, and
 * `chk_journal_line_number_within_count` bounds `line_number` by it, so with
 * `uq_journal_line_entry_number` a journal cannot hold more lines than it declares. The old
 * trigger's relation-level read lock on `journal_entry` is what made two tenants abort each other
 * under `SERIALIZABLE`; nothing here reads another tenant's rows.
 *
 * What is proved: every way an actor holding only `INSERT` could try to append to a committed
 * journal (the next line number, a repeated number, a line claiming another count), each refused by
 * the constraint that owns it and named; the header's count cannot be raised under its lines; every
 * legitimate write shape the old guard had to leave alone (a journal built a line at a time, the
 * engine's one multi-row statement, a set-based statement feeding several journals, a reversal);
 * that the CHECK is what refuses the append, by dropping it in a rolled-back owner transaction; and
 * that `journal_line` carries no trigger any more.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class JournalLineCountConstraintIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val postingService: PostingService,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = JournalSchemaFixture(dsl)

    /** For the fixture writes only; the one production write goes through [fx]. */
    private val transactions = TransactionTemplate(transactionManager)
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            fixture,
            postings,
        )

    @Test
    fun `a later transaction cannot append the next line number to a full journal`() {
        val tenant = fixture.createTenant("line-count-next-number")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }
        assertEquals(LINES_PER_JOURNAL, linesOf(journalId), "committed holding its declared lines")

        assertViolates("chk_journal_line_number_within_count") {
            fixture.insertJournalLine(
                tenant,
                journalId,
                lineNumber = THREE_LINES,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
        }
        assertEquals(LINES_PER_JOURNAL, linesOf(journalId), "a refused append changes nothing")
    }

    @Test
    fun `a repeated line number is refused by the unique key`() {
        val tenant = fixture.createTenant("line-count-duplicate-number")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }

        assertViolates("uq_journal_line_entry_number") {
            fixture.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
        }
        assertEquals(LINES_PER_JOURNAL, linesOf(journalId))
    }

    @Test
    fun `a line claiming a count its header does not declare is refused by the agreement key`() {
        val tenant = fixture.createTenant("line-count-claimed-count")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }

        // The attacker's best move: number the line inside a count it makes up. The CHECK is
        // satisfied (3 is between 1 and 3); the key names the header's real count.
        assertViolates("fk_journal_line_entry_agreement") {
            fixture.insertJournalLine(
                tenant,
                journalId,
                lineNumber = THREE_LINES,
                entryLineCount = THREE_LINES,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
        }
        // And claiming the real count with a number inside it collides with a line that exists.
        assertViolates("uq_journal_line_entry_number") {
            fixture.insertJournalLine(tenant, journalId, lineNumber = 1)
        }
        assertEquals(LINES_PER_JOURNAL, linesOf(journalId))
    }

    @Test
    fun `a line numbered outside one to its count is refused whatever the header says`() {
        val tenant = fixture.createTenant("line-count-number-range")
        fixture.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)

            assertViolates("chk_journal_line_number_within_count") {
                journal.inTransaction {
                    it.insertJournalLine(tenant, journalId, lineNumber = THREE_LINES)
                }
            }
            assertViolates("chk_journal_line_number") {
                journal.inTransaction { it.insertJournalLine(tenant, journalId, lineNumber = 0) }
            }
        }
    }

    @Test
    fun `a journal built one line per statement is accepted up to its declared count`() {
        val tenant = fixture.createTenant("line-count-per-line")
        fixture.inTransaction { journal ->
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    lineCount = THREE_LINES,
                    totalDebit = TWO_HUNDRED,
                    totalCredit = TWO_HUNDRED,
                )

            journal.insertJournalLine(tenant, journalId, lineNumber = 1)
            assertEquals(
                1,
                linesOf(journalId),
                "fewer lines than declared is legal mid-transaction",
            )
            journal.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = TWO_HUNDRED,
            )
            journal.insertJournalLine(tenant, journalId, lineNumber = THREE_LINES)
            assertEquals(THREE_LINES, linesOf(journalId), "a header declaring three accepts three")

            assertViolates("chk_journal_line_number_within_count") {
                // A savepoint, so the refusal rolls back only the fourth line.
                journal.inTransaction { it.insertJournalLine(tenant, journalId, lineNumber = 4) }
            }
        }
    }

    @Test
    fun `the engine's one-statement write commits and its journal cannot afterwards grow`() {
        val tenant = fx.provisionTenant("line-count-engine")
        val receipt = fx.postOriginal(tenant, debit = "750.00")

        assertEquals(LINES_PER_JOURNAL, linesOf(receipt.journalEntryId))
        assertEquals(
            linesOf(receipt.journalEntryId),
            declaredLineCountOf(receipt.journalEntryId),
            "the engine writes line_count as the size of the line set it inserts",
        )
        assertEquals(
            setOf(LINES_PER_JOURNAL),
            dsl
                .selectDistinct(JOURNAL_LINE.ENTRY_LINE_COUNT)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId))
                .fetchSet(JOURNAL_LINE.ENTRY_LINE_COUNT),
            "every engine-written line carries its header's declared count",
        )

        assertViolates("chk_journal_line_number_within_count") {
            appendClonedLine(
                tenant.organisationId,
                receipt.journalEntryId,
                lineNumber = THREE_LINES,
            )
        }
    }

    @Test
    fun `a reversal writes a new journal in a later transaction and is permitted`() {
        // A new journal_entry is not an append to an old one (ADR 0020), and the key says nothing
        // about it. The original is proved untouched.
        val tenant = fx.provisionTenant("line-count-reversal")
        val original = fx.postOriginal(tenant, debit = "300.00")
        val originalRows = fx.rowsOf(tenant, original.journalEntryId)

        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Mis-keyed"),
                )
            }

        assertEquals(LINES_PER_JOURNAL, linesOf(reversal.journalEntryId))
        assertEquals(originalRows, fx.rowsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `one statement may seed many journals, and is refused whole when one overshoots`() {
        val sound = fixture.createTenant("line-count-set-based")
        fixture.inTransaction { journal ->
            repeat(JOURNALS_PER_STATEMENT) { journal.insertJournalEntry(sound) }
            seedLinesInOneStatement(sound)
        }
        assertEquals(JOURNALS_PER_STATEMENT * LINES_PER_JOURNAL, linesOfTenant(sound))

        val spoilt = fixture.createTenant("line-count-set-based-spoilt")
        // Rolled back at the end: headers whose lines were refused cannot commit since V46.
        transactions.execute { status ->
            status.setRollbackOnly()
            val journals = List(JOURNALS_PER_STATEMENT) { fixture.insertJournalEntry(spoilt) }
            assertViolates("chk_journal_line_number_within_count") {
                fixture.inTransaction {
                    seedLinesInOneStatement(spoilt, overshooting = journals.last())
                }
            }
            assertEquals(0, linesOfTenant(spoilt), "the statement is refused whole")
        }
    }

    @Test
    fun `raising line_count under the lines is refused for the owner and the application alike`() {
        // V13's limit (a), closed: the count a line carries is part of the key, so the header's
        // count cannot move under its lines. The application cannot UPDATE journal_entry at all
        // (V42); the owner, whom no REVOKE binds, is stopped by the key.
        val tenant = fixture.createTenant("line-count-raise")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }

        assertPrivilegeRefused("raising line_count") {
            dsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.LINE_COUNT, THREE_LINES)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertViolates("fk_journal_line_entry_agreement") {
            database.ownerDsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.LINE_COUNT, THREE_LINES)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertEquals(LINES_PER_JOURNAL, declaredLineCountOf(journalId))
    }

    @Test
    fun `with the CHECK dropped the same append succeeds, so the CHECK is what refuses it`() {
        // The mutation check, run rather than argued: an append of a distinct line_number breaks
        // no key and no foreign key, so only the CHECK has an opinion. Dropped inside an owner
        // transaction that is rolled back, the same statement lands.
        val tenant = fixture.createTenant("line-count-mutation")
        val journalId = transactions.execute { fixture.insertBalancedJournal(tenant) }

        assertPrivilegeRefused("dropping the CHECK") {
            dsl.execute(
                DROP_CHECK,
            )
        }
        ownerRolledBack { owner ->
            owner.execute(
                DROP_CHECK,
            )
            appendClonedLine(tenant.organisationId, journalId, lineNumber = THREE_LINES, on = owner)
            assertEquals(THREE_LINES, linesOf(journalId, owner), "the third line lands, unguarded")
        }
        assertEquals(LINES_PER_JOURNAL, linesOf(journalId), "rolled back with the drop")
    }

    @Test
    fun `journal_line carries no trigger and V13's function is gone`() {
        // The point of V50: a trigger that reads journal_entry took a relation-level SIREAD lock
        // over every tenant's headers (#419). The only trigger is V46's, on journal_entry.
        assertEquals(
            emptyList(),
            dsl
                .fetch(TRIGGERS_ON_JOURNAL_LINE)
                .map { it.get(0, String::class.java) },
            "journal_line must carry no trigger; a ledger append rule is a key or a CHECK",
        )
        assertEquals(
            0,
            dsl.fetchSingle(GUARD_FUNCTIONS).get(0, Int::class.java),
            "fn_journal_line_append_guard was dropped with its trigger",
        )
    }

    /** Runs [block] on the owner's connection in a transaction that is always rolled back. */
    private fun ownerRolledBack(block: (DSLContext) -> Unit) {
        runCatching {
            database.ownerDsl.transaction { configuration ->
                block(configuration.dsl())
                throw RolledBack()
            }
        }.onFailure { if (it !is RolledBack) throw it }
    }

    private class RolledBack : RuntimeException()

    /**
     * Clones line 1 of [journalEntryId] under [lineNumber], claiming the header's declared count:
     * one more line, everything else equal.
     */
    private fun appendClonedLine(
        organisationId: UUID,
        journalEntryId: UUID,
        lineNumber: Int,
        on: DSLContext = dsl,
    ) = on.execute(
        """
        INSERT INTO public.journal_line (
            organisation_id, journal_entry_id, line_number, entry_line_count, gl_account_id,
            branch_id, fiscal_period_id, posting_date, direction, currency_code, amount,
            functional_currency_code, functional_amount, exchange_rate, source_module, created_at
        )
        SELECT l.organisation_id, l.journal_entry_id, ?, l.entry_line_count, l.gl_account_id,
               l.branch_id, l.fiscal_period_id, l.posting_date, l.direction, l.currency_code,
               l.amount, l.functional_currency_code, l.functional_amount, l.exchange_rate,
               l.source_module, NOW()
        FROM public.journal_line l
        WHERE l.organisation_id = ? AND l.journal_entry_id = ? AND l.line_number = 1
        """.trimIndent(),
        lineNumber,
        organisationId,
        journalEntryId,
    )

    /**
     * Writes two lines for every one of [tenant]'s journals that has none yet, in one statement,
     * and a third for [overshooting] so that one journal exceeds the two its header declares.
     */
    private fun seedLinesInOneStatement(
        tenant: JournalSchemaFixture.Tenant,
        overshooting: UUID = NO_SUCH_JOURNAL,
    ) = dsl.execute(
        SEED_LINES_SQL,
        tenant.debitAccountId,
        tenant.organisationId,
        overshooting,
    )

    private fun linesOf(
        journalEntryId: UUID,
        on: DSLContext = dsl,
    ): Int = on.fetchCount(JOURNAL_LINE, JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalEntryId))

    private fun linesOfTenant(tenant: JournalSchemaFixture.Tenant): Int =
        dsl.fetchCount(JOURNAL_LINE, JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))

    private fun declaredLineCountOf(journalEntryId: UUID): Int =
        dsl
            .select(JOURNAL_ENTRY.LINE_COUNT)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ID.eq(journalEntryId))
            .fetchOne(JOURNAL_ENTRY.LINE_COUNT)!!

    private companion object {
        const val DROP_CHECK =
            "ALTER TABLE public.journal_line DROP CONSTRAINT chk_journal_line_number_within_count"
        const val LINES_PER_JOURNAL = 2
        const val THREE_LINES = 3
        const val JOURNALS_PER_STATEMENT = 4

        /** The header total of the three-line journal: 100 + 100 debit against 200 credit. */
        val TWO_HUNDRED: BigDecimal = BigDecimal("200.000000")

        /** A journal id no row carries, so the set-based seed writes no third line by default. */
        val NO_SUCH_JOURNAL: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")

        /** Every non-internal trigger on `journal_line`; the RI triggers are `tgisinternal`. */
        val TRIGGERS_ON_JOURNAL_LINE =
            """
            SELECT pg_get_triggerdef(t.oid)
            FROM pg_trigger t
            JOIN pg_class c ON c.oid = t.tgrelid
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relname = 'journal_line' AND NOT t.tgisinternal
            """.trimIndent()

        val GUARD_FUNCTIONS =
            """
            SELECT count(*)::int FROM pg_proc p
            JOIN pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = 'public' AND p.proname = 'fn_journal_line_append_guard'
            """.trimIndent()

        /** One statement, every journal of a tenant that has no lines yet; see the helper. */
        val SEED_LINES_SQL =
            """
            INSERT INTO public.journal_line (
                organisation_id, journal_entry_id, line_number, entry_line_count, gl_account_id,
                branch_id, fiscal_period_id, posting_date, direction, currency_code, amount,
                functional_currency_code, functional_amount, exchange_rate, source_module,
                created_at
            )
            SELECT e.organisation_id, e.id, leg, e.line_count, ?, e.branch_id, e.fiscal_period_id,
                   e.posting_date, CASE WHEN leg = 1 THEN 'DEBIT' ELSE 'CREDIT' END,
                   'KES', 100, 'KES', 100, 1, 'savings', NOW()
            FROM public.journal_entry e
            CROSS JOIN generate_series(1, 3) AS leg
            WHERE e.organisation_id = ?
              AND NOT EXISTS (
                  SELECT 1 FROM public.journal_line l
                  WHERE l.organisation_id = e.organisation_id AND l.journal_entry_id = e.id
              )
              AND (leg <= 2 OR e.id = ?)
            """.trimIndent()
    }
}
