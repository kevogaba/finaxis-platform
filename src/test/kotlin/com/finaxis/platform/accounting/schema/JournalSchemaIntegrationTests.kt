package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What PostgreSQL enforces about the journal, proved against PostgreSQL.
 *
 * Every rule here is stated in `docs/database/accounting-erd.md` under *"Column definitions for
 * the issue #40 tables"*. The document is the authority; these tests are what stop it and the
 * schema drifting apart. Each rejection asserts the **named** constraint, so a test cannot pass
 * because a different constraint happened to fire first.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a balanced two-line journal is accepted and its signed amounts are generated`() {
        // The positive control. Every other test here asserts a rejection, and all of them would
        // pass against a table that rejected everything.
        val tenant = fixture.createTenant("journal-positive")

        val journalId = fixture.insertBalancedJournal(tenant)

        val signed =
            dsl
                .select(JOURNAL_LINE.DIRECTION, JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch { it.value1() to it.value2()!!.toPlainString() }
        assertEquals(
            listOf("DEBIT" to "100.000000", "CREDIT" to "-100.000000"),
            signed,
            "signed_functional_amount is generated: positive for a debit, negative for a credit",
        )
    }

    @Test
    fun `the immutable tables carry no update columns and no row version`() {
        // ADR 0020: the absence is the point. There is no column for an update to maintain, so the
        // schema itself says the row is append-only.
        listOf("journal_entry", "journal_line").forEach { table ->
            val columns = columnsOf(table)
            assertTrue("created_at" in columns && "created_by" in columns, "$table audit set")
            assertTrue(
                columns.none { it in setOf("updated_at", "updated_by", "row_version") },
                "$table must carry no mutable audit column, but has $columns",
            )
        }
        assertTrue("row_version" in columnsOf("posting_request"), "the request stays mutable")
    }

    @Test
    fun `the fingerprint's column comment describes the caller's inputs, never the legs`() {
        // V16 restates V7's comment, which listed "legs" among the fingerprint's inputs - the
        // opposite of ADR 0023 and of PostingFingerprint. The operator reads this, not the ERD.
        val comment =
            dsl
                .resultQuery(
                    "SELECT col_description('posting_request'::regclass, attnum) FROM " +
                        "pg_attribute WHERE attrelid = 'posting_request'::regclass " +
                        "AND attname = 'request_fingerprint'",
                ).fetchOne(0, String::class.java)
                .orEmpty()
        assertTrue("ADR 0023" in comment, "the comment cites its authority: $comment")
        assertTrue("Never the resolved legs" in comment, "and states the exclusion: $comment")
        assertTrue("currency and legs" !in comment, "V7's wording is gone: $comment")
    }

    @Test
    fun `a zero or negative line amount is rejected`() {
        val tenant = fixture.createTenant("journal-amount")
        // A committed, balanced parent: since V46 a header commits only with its lines. Each
        // CHECK below is evaluated before the row exists.
        val journalId = fixture.insertBalancedJournal(tenant)

        assertViolates("chk_journal_line_amount") {
            fixture.insertJournalLine(tenant, journalId, amount = BigDecimal.ZERO)
        }
        assertViolates("chk_journal_line_amount") {
            fixture.insertJournalLine(tenant, journalId, amount = BigDecimal("-1"))
        }
        // The invariant column, independently: a conversion defect writing a zero functional
        // amount would satisfy every other constraint while cancelling a balance.
        assertViolates("chk_journal_line_functional_amount") {
            fixture.insertJournalLine(tenant, journalId, functionalAmount = BigDecimal.ZERO)
        }
        assertViolates("chk_journal_line_exchange_rate") {
            fixture.insertJournalLine(tenant, journalId, exchangeRate = BigDecimal.ZERO)
        }
    }

    @Test
    fun `an unbalanced or degenerate header is rejected`() {
        val tenant = fixture.createTenant("journal-header")

        assertViolates("chk_journal_entry_balanced") {
            fixture.insertJournalEntry(tenant, totalCredit = BigDecimal("99.000000"))
        }
        assertViolates("chk_journal_entry_total_positive") {
            fixture.insertJournalEntry(
                tenant,
                totalDebit = BigDecimal.ZERO,
                totalCredit = BigDecimal.ZERO,
            )
        }
        assertViolates("chk_journal_entry_line_count") {
            fixture.insertJournalEntry(tenant, lineCount = 1)
        }
        assertViolates("chk_journal_entry_number") {
            fixture.insertJournalEntry(tenant, entryNumber = 0)
        }
    }

    @Test
    fun `entry numbers are unique per tenant and a request produces at most one journal`() {
        val tenant = fixture.createTenant("journal-uniqueness")
        val requestId = fixture.insertPostingRequest(tenant.organisationId)
        fixture.inTransaction { journal ->
            journal.insertBalancedLines(
                tenant,
                journal.insertJournalEntry(tenant, postingRequestId = requestId, entryNumber = 1),
            )
        }

        assertViolates("uq_journal_entry_number") {
            fixture.insertJournalEntry(tenant, entryNumber = 1)
        }
        assertViolates("uq_journal_entry_posting_request_branch") {
            fixture.insertJournalEntry(tenant, postingRequestId = requestId, entryNumber = 2)
        }
        // The same number in another tenant is fine: numbering is per tenant, not global.
        val other = fixture.createTenant("journal-uniqueness-other")
        fixture.insertBalancedJournal(other, entryNumber = 1)
    }

    @Test
    fun `two journals of one request commit in different branches and not in one branch`() {
        val tenant = fixture.createTenant("journal-per-branch")
        val branchB = fixture.insertBranch(tenant.organisationId, "B")
        val branchC = fixture.insertBranch(tenant.organisationId, "C")
        val requestId = fixture.insertPostingRequest(tenant.organisationId)
        fixture.inTransaction { journal ->
            journal.balancedJournalIn(tenant, requestId, 1, tenant.branchId)
            journal.balancedJournalIn(tenant, requestId, 2, branchB)
            journal.balancedJournalIn(tenant, requestId, 3, branchC)
        }

        assertViolates("uq_journal_entry_posting_request_branch") {
            fixture.insertJournalEntry(
                tenant,
                postingRequestId = requestId,
                entryNumber = 4,
                branchId = branchB,
            )
        }
        // The head office is one branch like any other: its own journal, once.
        val headOffice = fixture.insertPostingRequest(tenant.organisationId)
        fixture.inTransaction { journal -> journal.balancedJournalIn(tenant, headOffice, 5, null) }
        assertViolates("uq_journal_entry_posting_request_branch") {
            fixture.inTransaction { journal ->
                journal.balancedJournalIn(tenant, headOffice, 6, null)
            }
        }
    }

    /** A header with its two balanced lines, in the caller's transaction, in [branchId]. */
    private fun JournalSchemaFixture.balancedJournalIn(
        tenant: JournalSchemaFixture.Tenant,
        requestId: UUID,
        entryNumber: Long,
        branchId: UUID?,
    ) {
        val journalId =
            insertJournalEntry(
                tenant,
                postingRequestId = requestId,
                entryNumber = entryNumber,
                branchId = branchId,
            )
        insertJournalLine(tenant, journalId, lineNumber = 1, branchId = branchId)
        insertJournalLine(
            tenant,
            journalId,
            lineNumber = 2,
            glAccountId = tenant.creditAccountId,
            direction = "CREDIT",
            branchId = branchId,
        )
    }

    @Test
    fun `the reversal link and the REVERSAL type are equivalent`() {
        val tenant = fixture.createTenant("journal-reversal-link")
        val original = fixture.insertBalancedJournal(tenant)

        assertViolates("chk_journal_entry_reversal_link") {
            fixture.insertJournalEntry(tenant, entryType = "REVERSAL")
        }
        assertViolates("chk_journal_entry_reversal_link") {
            fixture.insertJournalEntry(
                tenant,
                entryType = "STANDARD",
                reversesJournalEntryId = original,
            )
        }
        assertViolates("chk_journal_entry_type") {
            fixture.insertJournalEntry(tenant, entryType = "CORRECTION")
        }
    }

    @Test
    fun `a journal is reversed at most once and never by itself`() {
        val tenant = fixture.createTenant("journal-reversal-once")
        val original = fixture.insertBalancedJournal(tenant)
        fixture.inTransaction { journal ->
            journal.insertBalancedLines(
                tenant,
                journal.insertJournalEntry(
                    tenant,
                    entryType = "REVERSAL",
                    reversesJournalEntryId = original,
                ),
            )
        }

        assertViolates("uq_journal_entry_reversal_once") {
            fixture.insertJournalEntry(
                tenant,
                entryType = "REVERSAL",
                reversesJournalEntryId = original,
            )
        }
        // Self-reversal needs the id before the insert, which the application never has; the
        // CHECK exists for a row written outside the application.
        val selfId = UUID.randomUUID()
        assertViolates("chk_journal_entry_not_self_reversal") {
            fixture.insertJournalEntry(
                tenant,
                entryType = "REVERSAL",
                reversesJournalEntryId = selfId,
                id = selfId,
            )
        }
    }

    @Test
    fun `cross-tenant lines journals and reversals are impossible`() {
        val tenant = fixture.createTenant("journal-tenant-a")
        val other = fixture.createTenant("journal-tenant-b")
        fixture.insertBalancedJournal(tenant)
        val otherJournalId = fixture.insertBalancedJournal(other)

        // A line naming another tenant's account, journal or period.
        //
        // The journal is open (it declares three lines and holds none), because a line must be
        // numbered within its header's declared count (V50): against a full journal the CHECK,
        // which PostgreSQL evaluates before the row exists, would answer before any foreign key.
        // The foreign keys' immediate RI checks fire as the row is inserted.
        fixture.inRolledBackTransaction { journal ->
            val open = journal.insertJournalEntry(tenant, lineCount = 3)
            // V48 replaced V7's fk_journal_line_account with fk_journal_line_account_currency,
            // which still names the tenant and the account first.
            assertViolates("fk_journal_line_account_currency") {
                journal.inTransaction {
                    it.insertJournalLine(tenant, open, glAccountId = other.debitAccountId)
                }
            }
            assertViolates("fk_journal_line_fiscal_period") {
                journal.inTransaction {
                    it.insertJournalLine(tenant, open, fiscalPeriodId = other.fiscalPeriodId)
                }
            }
        }
        // V40 replaced V7's fk_journal_line_entry with the agreement key, which still names the
        // tenant and the journal first, so a line pointing at another tenant's journal lands here.
        assertViolates("fk_journal_line_entry_agreement") {
            fixture.insertJournalLine(tenant, otherJournalId, lineNumber = 1)
        }
        // A journal bound to another tenant's period, branch or request.
        assertViolates("fk_journal_entry_fiscal_period") {
            fixture.insertJournalEntry(tenant, fiscalPeriodId = other.fiscalPeriodId)
        }
        assertViolates("fk_journal_entry_branch") {
            fixture.insertJournalEntry(tenant, branchId = other.branchId)
        }
        assertViolates("fk_journal_entry_posting_request") {
            fixture.insertJournalEntry(
                tenant,
                postingRequestId = fixture.insertPostingRequest(other.organisationId),
            )
        }
        // A reversal pointing across tenants.
        assertViolates("fk_journal_entry_reverses") {
            fixture.insertJournalEntry(
                tenant,
                entryType = "REVERSAL",
                reversesJournalEntryId = otherJournalId,
            )
        }
        // A correction pointing across tenants.
        assertViolates("fk_posting_request_corrects") {
            fixture.insertPostingRequest(
                tenant.organisationId,
                correctsPostingRequestId = fixture.insertPostingRequest(other.organisationId),
            )
        }
    }

    @Test
    fun `line numbers are unique within a journal`() {
        val tenant = fixture.createTenant("journal-line-number")
        // Lines 1 and 2 committed with their header; each refusal below is raised by the
        // constraint it names.
        val journalId = fixture.insertBalancedJournal(tenant)

        assertViolates("uq_journal_line_entry_number") {
            fixture.insertJournalLine(tenant, journalId, lineNumber = 1, direction = "CREDIT")
        }
        assertViolates("chk_journal_line_number") {
            fixture.insertJournalLine(tenant, journalId, lineNumber = 0)
        }
        assertViolates("chk_journal_line_direction") {
            fixture.insertJournalLine(tenant, journalId, lineNumber = 2, direction = "DR")
        }
    }

    @Test
    fun `the source reference is the tenant-scoped idempotency key`() {
        val tenant = fixture.createTenant("request-idempotency")
        val other = fixture.createTenant("request-idempotency-other")
        fixture.insertPostingRequest(tenant.organisationId, sourceReference = "deposit-1")

        assertViolates("uq_posting_request_source") {
            fixture.insertPostingRequest(tenant.organisationId, sourceReference = "deposit-1")
        }
        // Scoped by module and by tenant: the same reference from another module or tenant is a
        // different business event.
        fixture.insertPostingRequest(
            tenant.organisationId,
            sourceReference = "deposit-1",
            sourceModule = "loans",
        )
        fixture.insertPostingRequest(other.organisationId, sourceReference = "deposit-1")
    }

    @Test
    fun `a request's status and posted_at move together and its shape is bounded`() {
        val tenant = fixture.createTenant("request-status")

        assertViolates("chk_posting_request_posted_at") {
            fixture.insertPostingRequest(tenant.organisationId, status = "POSTED", postedAt = false)
        }
        assertViolates("chk_posting_request_posted_at") {
            fixture.insertPostingRequest(tenant.organisationId, status = "PENDING", postedAt = true)
        }
        assertViolates("chk_posting_request_status") {
            fixture.insertPostingRequest(
                tenant.organisationId,
                status = "REJECTED",
                postedAt = false,
            )
        }
        assertViolates("chk_posting_request_dates") {
            fixture.insertPostingRequest(
                tenant.organisationId,
                postingDate = PERIOD_DAY.plusDays(1),
            )
        }
        assertViolates("chk_posting_request_fingerprint") {
            fixture.insertPostingRequest(tenant.organisationId, fingerprint = "not-a-digest")
        }
        assertViolates("chk_posting_request_event_code") {
            fixture.insertPostingRequest(tenant.organisationId, eventCode = "savings deposit")
        }
        // A key column of idx_posting_request_source_entity, so it is bounded like the module.
        assertViolates("chk_posting_request_source_entity_type") {
            fixture.insertPostingRequest(
                tenant.organisationId,
                sourceEntityType = "a".repeat(300),
            )
        }
        // Whitespace is not a durable identity: it would make every later posting of that module
        // a retry of the first.
        assertViolates("chk_posting_request_source_reference") {
            fixture.insertPostingRequest(tenant.organisationId, sourceReference = "   ")
        }
        assertViolates("chk_posting_request_not_self_correction") {
            val id = UUID.randomUUID()
            fixture.insertPostingRequest(
                tenant.organisationId,
                status = "PENDING",
                correctsPostingRequestId = id,
                id = id,
            )
        }
    }

    @Test
    fun `a request is replaced at most once`() {
        val tenant = fixture.createTenant("request-corrects")
        val original = fixture.insertPostingRequest(tenant.organisationId)
        fixture.insertPostingRequest(
            tenant.organisationId,
            correctsPostingRequestId = original,
            sourceReference = "correction-1",
        )

        // A second correction of the same request, under a different source reference, would
        // duplicate the replacement financial effect.
        assertViolates("uq_posting_request_corrects") {
            fixture.insertPostingRequest(
                tenant.organisationId,
                correctsPostingRequestId = original,
                sourceReference = "correction-2",
            )
        }
    }

    @Test
    fun `the generated column cannot be written`() {
        // Plain SQL on purpose: jOOQ knows signed_functional_amount is generated and will not set
        // it, so the only way to prove the database refuses the write is to bypass jOOQ's own
        // protection.
        val tenant = fixture.createTenant("journal-generated")
        val journalId = fixture.insertBalancedJournal(tenant)

        val failure =
            assertFailsWith<DataAccessException> {
                dsl.execute(
                    """
                    INSERT INTO journal_line (
                        organisation_id, journal_entry_id, line_number, entry_line_count,
                        gl_account_id, fiscal_period_id, posting_date, direction, currency_code,
                        amount, functional_currency_code, functional_amount, exchange_rate,
                        signed_functional_amount, source_module, created_at
                    )
                    VALUES (?, ?, 1, 2, ?, ?, ?, 'DEBIT', 'KES', 100, 'KES', 100, 1, 100,
                            'savings', NOW())
                    """.trimIndent(),
                    tenant.organisationId,
                    journalId,
                    tenant.debitAccountId,
                    tenant.fiscalPeriodId,
                    PERIOD_DAY,
                )
            }
        assertTrue(
            failure.mostSpecificCause.message
                .orEmpty()
                .contains("generated"),
            "expected the generated-column error, got: ${failure.mostSpecificCause.message}",
        )
    }

    @Test
    fun `every organisation holds the seeded reference sequences after the backfills`() {
        // The debt #36 recorded: V2 and V3 create organisations in SQL with no reference_sequence
        // rows, so the bootstrap tenants had no JOURNAL counter to lock. V7 backfills every
        // organisation that existed when it ran; a tenant provisioned by the application seeds
        // its own rows and is untouched. Organisations created by other tests after the
        // migration, through raw inserts, are legitimately outside the backfill.
        listOf(PLATFORM_ORGANISATION_ID, BOOTSTRAP_ORGANISATION_ID).forEach { organisationId ->
            val codes =
                dsl
                    .select(REFERENCE_SEQUENCE.SEQUENCE_CODE)
                    .from(REFERENCE_SEQUENCE)
                    .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
                    .fetch(REFERENCE_SEQUENCE.SEQUENCE_CODE)
                    .toSet()
            assertEquals(
                setOf("MEMBER", "TRANSACTION", "JOURNAL", "SACCO_MEMBER"),
                codes,
                "the SQL-created organisation $organisationId must hold exactly the seeded codes",
            )
        }
        assertTrue(
            dsl.fetchExists(
                DSL
                    .selectOne()
                    .from(ORGANISATION)
                    .where(ORGANISATION.ID.eq(BOOTSTRAP_ORGANISATION_ID)),
            ),
            "the bootstrap tenant the assertion above depends on exists",
        )
    }

    @Test
    fun `the agreement key replaced the entry key and is immediate, validated and stored`() {
        // Behaviour cannot see these: a deferrable key would still reject each insert at commit,
        // an unvalidated one would still reject each NEW row, and the old key would still be
        // there beside the new one doing the same lookup twice. Asserted from the catalogue.
        val keyColumns =
            dsl
                .fetch(
                    """
                    SELECT c.conname, c.condeferrable, c.convalidated,
                           (SELECT string_agg(a.attname, ',' ORDER BY k.ord)
                            FROM unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord)
                            JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                           ) AS columns
                    FROM pg_constraint c
                    WHERE c.conrelid = 'journal_line'::regclass AND c.contype = 'f'
                      AND c.confrelid = 'journal_entry'::regclass
                    """.trimIndent(),
                ).associateBy { it.get("conname", String::class.java) }

        assertEquals(
            setOf("fk_journal_line_entry_agreement"),
            keyColumns.keys,
            "exactly one key from journal_line to journal_entry: V7's was replaced, not kept",
        )
        val key = keyColumns.getValue("fk_journal_line_entry_agreement")
        assertEquals(false, key.get("condeferrable"), "checked per row, not at commit")
        assertEquals(true, key.get("convalidated"))
        assertEquals(
            "organisation_id,journal_entry_id,fiscal_period_id,posting_date," +
                "functional_currency_code,branch_key,entry_line_count",
            key.get("columns"),
            "V48 rebuilt the key without the transaction currency, so a journal may hold " +
                "several, and V50 added the declared line count",
        )
        listOf("journal_entry", "journal_line").forEach { table ->
            assertEquals(
                "s",
                dsl
                    .fetchOne(
                        "SELECT attgenerated FROM pg_attribute " +
                            "WHERE attrelid = ?::regclass AND attname = 'branch_key'",
                        table,
                    )?.get(0, String::class.java),
                "$table.branch_key is a STORED generated column, the only kind a key may use",
            )
        }
    }

    // The header-versus-lines proof is no longer tested here. This class used to run a copy of the
    // query against a sound ledger and assert that it returned nothing, which a query that always
    // returned nothing would also pass. The shipped proofs are exercised against injected
    // violations, from the text of their files, by JournalProofQueriesIntegrationTests.

    private fun columnsOf(table: String): Set<String> =
        dsl
            .fetch(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ?
                """.trimIndent(),
                table,
            ).map { it.get(0, String::class.java) }
            .toSet()

    private companion object {
        /** `V2`'s `PLATFORM` organisation. */
        val PLATFORM_ORGANISATION_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")

        /** `V3`'s bootstrap tenant. */
        val BOOTSTRAP_ORGANISATION_ID: UUID =
            UUID.fromString("22222222-2222-2222-2222-222222222222")
    }
}
