package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The accounting review's journal attack scenarios, promoted from a one-off script to a permanent
 * regression suite (issue #360). Each scenario is **either refused by PostgreSQL or reported by an
 * operator proof query**, exactly as `docs/database/accounting-erd.md` records under *"What the
 * database does not enforce after `V40`"*; none is allowed to be silently accepted.
 *
 * Two halves run side by side. What the database **refuses** asserts the *named* constraint, so a
 * scenario cannot pass because some other constraint fired. What it **accepts** is asserted as an
 * acceptance, on purpose, and then shown to be reported by the proof query - so the residual risk
 * is a tested fact and not a sentence. Commit-time balance (#361, `V46`) has turned the balance
 * acceptances into refusals; the proof still reports what the owner can plant past it.
 * Immutability (#359, `V42`) did the same for the application's rewrites: every rewrite below
 * is first shown refused to the application's own connection (SQLSTATE `42501`), then performed
 * as the table owner, whom PostgreSQL never binds by a `REVOKE`, and shown reported by the proofs.
 *
 * Every scenario writes into a tenant of its own, so the proof queries - which are per tenant -
 * see only what the scenario planted.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalIntegrityAttackTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    jdbcTemplate: JdbcTemplate,
) {
    /** The table owner: the only role that may still rewrite a committed journal (`V42`). */
    private val owner = database.ownerDsl
    private val fixture = JournalSchemaFixture(dsl)
    private val proofs = JournalProofQueries(NamedParameterJdbcTemplate(jdbcTemplate))

    // ---- header mismatch, cross-period line and currency mismatch: refused ----------------------

    @Test
    fun `a line filed against another period than its header is refused`() {
        val tenant = fixture.createTenant("attack-cross-period")
        val nextPeriod = fixture.insertNextPeriod(tenant)
        fixture.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)

            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) {
                    it.insertJournalLine(tenant, journalId, fiscalPeriodId = nextPeriod)
                }
            }
            // The control: the same line in the header's own period is accepted, so the refusal
            // above is the period and not something else about the row.
            journal.insertJournalLine(tenant, journalId)
            assertEquals(1, linesOf(journalId))
        }
    }

    @Test
    fun `a line carrying another posting date than its header is refused`() {
        val tenant = fixture.createTenant("attack-posting-date")
        fixture.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)

            // Still inside the header's own period: the date, not the period, is what disagrees.
            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) {
                    it.insertJournalLine(tenant, journalId, postingDate = PERIOD_DAY.plusDays(1))
                }
            }
            assertEquals(0, linesOf(journalId))
        }
    }

    @Test
    fun `a line outside its account's currency or its header's functional currency is refused`() {
        val tenant = fixture.createTenant("attack-currency")
        val usdAccount =
            fixture.insertAccount(tenant.organisationId, "1110", "ASSET", currencyCode = "USD")
        fixture.inRolledBackTransaction { journal ->
            // Totals of the control below: 1,300 KES each side.
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = USD_LINE_FUNCTIONAL,
                    totalCredit = USD_LINE_FUNCTIONAL,
                )

            // V48: a USD line on the tenant's KES account. The header no longer pins the line's
            // transaction currency, the account does (fk_journal_line_account_currency).
            assertViolates(ACCOUNT_CURRENCY_KEY) {
                savepoint(journal) { insertUsdLine(it, tenant, journalId, tenant.debitAccountId) }
            }
            // A line that agrees with its account but not with its header's functional currency
            // is still the agreement key's.
            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) {
                    it.insertJournalLine(
                        tenant,
                        journalId,
                        currencyCode = "KES",
                        functionalCurrencyCode = "USD",
                    )
                }
            }
            assertEquals(0, linesOf(journalId))

            // The control: the same USD line on an account that holds USD is accepted under a KES
            // header (V48 rebuilt the agreement key without the transaction currency), and with a
            // KES line beside it the journal balances in functional amounts, so V46's check passes
            // when it is moved to now. Rolled back, so no other test's proof sees the journal.
            insertUsdLine(journal, tenant, journalId, usdAccount)
            journal.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = USD_LINE_FUNCTIONAL,
            )
            dsl.execute("SET CONSTRAINTS $BALANCE_TRIGGER IMMEDIATE")
            assertEquals(2, linesOf(journalId))
        }
    }

    /** Line 1 of [journalId]: 10 USD at 130, a debit of 1,300 KES, on [accountId]. */
    private fun insertUsdLine(
        journal: JournalSchemaFixture,
        tenant: Tenant,
        journalId: UUID,
        accountId: UUID,
    ) = journal.insertJournalLine(
        tenant,
        journalId,
        glAccountId = accountId,
        currencyCode = "USD",
        amount = BigDecimal("10.000000"),
        functionalAmount = USD_LINE_FUNCTIONAL,
        exchangeRate = BigDecimal("130"),
    )

    @Test
    fun `a line and its header must agree on the branch, including having none`() {
        val tenant = fixture.createTenant("attack-branch")
        val otherBranch = fixture.insertBranch(tenant.organisationId, "BR2")
        fixture.inRolledBackTransaction { journal ->
            val branched = journal.insertJournalEntry(tenant)
            val branchless = journal.insertJournalEntry(tenant, branchId = null)

            // A NULL line under a branched header: the case a plain composite key would skip.
            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) { it.insertJournalLine(tenant, branched, branchId = null) }
            }
            // A real but different branch of the same tenant.
            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) {
                    it.insertJournalLine(tenant, branched, branchId = otherBranch)
                }
            }
            // And the other direction: a branch under a branchless header.
            assertViolates(AGREEMENT_KEY) {
                savepoint(journal) {
                    it.insertJournalLine(tenant, branchless, branchId = tenant.branchId)
                }
            }
            // The controls. Head-office and tenant-level journals have no branch, and their lines
            // may carry none either; a branch-booked journal keeps its branch.
            journal.insertJournalLine(tenant, branchless, branchId = null)
            journal.insertJournalLine(tenant, branched)
            assertEquals(1, linesOf(branchless))
            assertEquals(1, linesOf(branched))
        }
    }

    @Test
    fun `the branch key's stand-in for no branch can never be a real branch`() {
        val tenant = fixture.createTenant("attack-nil-branch")
        // A branch that really does carry the all-zero identifier, so the branch foreign keys are
        // satisfied and the CHECKs are the only thing standing between it and a branchless line's
        // key. Nothing generates one (branch ids are uuidv7); the CHECKs exist so the key's
        // equivalence to NULL-safe equality is a constraint and not an assumption.
        fixture.insertBranch(tenant.organisationId, "NIL", id = NIL_UUID)

        assertViolates("chk_journal_entry_branch_not_nil") {
            fixture.insertJournalEntry(tenant, branchId = NIL_UUID)
        }
        fixture.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)
            assertViolates("chk_journal_line_branch_not_nil") {
                savepoint(journal) { it.insertJournalLine(tenant, journalId, branchId = NIL_UUID) }
            }
        }
    }

    @Test
    fun `a same-currency line that does not convert at par is refused and a foreign one is not`() {
        val tenant = fixture.createTenant("attack-identity")
        fixture.inRolledBackTransaction { journal ->
            val journalId = journal.insertJournalEntry(tenant)

            // Rate 7 on a line in the functional currency.
            assertViolates(IDENTITY_CHECK) {
                savepoint(journal) {
                    it.insertJournalLine(tenant, journalId, exchangeRate = BigDecimal("7"))
                }
            }
            // A functional amount that is not the amount (the review's 777-for-100 case).
            assertViolates(IDENTITY_CHECK) {
                savepoint(journal) {
                    it.insertJournalLine(
                        tenant,
                        journalId,
                        functionalAmount = BigDecimal("777.000000"),
                    )
                }
            }
            assertEquals(0, linesOf(journalId))
        }

        // Relaxed deliberately, for #122: a line NOT in the functional currency may carry any
        // positive rate. The check says nothing about it, and neither may this test. Since V48 a
        // USD line needs accounts that hold USD.
        val usdDebit =
            fixture.insertAccount(tenant.organisationId, "1110", "ASSET", currencyCode = "USD")
        val usdCredit =
            fixture.insertAccount(tenant.organisationId, "2110", "LIABILITY", currencyCode = "USD")
        val foreign =
            fixture.inTransaction { journal ->
                val entryId =
                    journal.insertJournalEntry(
                        tenant,
                        currencyCode = "USD",
                        totalDebit = BigDecimal("1300.000000"),
                        totalCredit = BigDecimal("1300.000000"),
                    )
                listOf("DEBIT", "CREDIT").forEachIndexed { index, direction ->
                    journal.insertJournalLine(
                        tenant,
                        entryId,
                        lineNumber = index + 1,
                        glAccountId = if (index == 0) usdDebit else usdCredit,
                        direction = direction,
                        currencyCode = "USD",
                        amount = BigDecimal("10.000000"),
                        functionalAmount = USD_LINE_FUNCTIONAL,
                        exchangeRate = BigDecimal("130"),
                    )
                }
                entryId
            }
        assertEquals(2, linesOf(foreign))
    }

    // ---- unbalanced journals: refused at commit (V46), reported by the proof when planted -------

    @Test
    fun `an unbalanced journal is refused at commit, and one planted past it is reported`() {
        // V46 (#361): the header is held to its lines when the transaction commits. Each case is
        // written whole, statement by statement, and refused only at the end - the property is
        // not true at any single statement. What the owner can still plant with every trigger
        // skipped, the header-versus-lines proof still reports.
        val tenant = fixture.createTenant("attack-unbalanced")
        val sound = fixture.insertBalancedJournal(tenant)

        assertRefusedAtCommit { attempt(tenant, "DEBIT" to HUNDRED, "DEBIT" to HUNDRED) }
        assertRefusedAtCommit { attempt(tenant, "DEBIT" to FIVE, "CREDIT" to FIVE) }
        assertRefusedAtCommit { attempt(tenant, "DEBIT" to HUNDRED, "CREDIT" to SIXTY) }
        assertEquals(setOf(sound), journalsOf(tenant), "a refused commit leaves nothing behind")

        val twoDebits = journal(tenant, "DEBIT" to HUNDRED, "DEBIT" to HUNDRED)
        val smallerLines = journal(tenant, "DEBIT" to FIVE, "CREDIT" to FIVE)
        val sixtyCredit = journal(tenant, "DEBIT" to HUNDRED, "CREDIT" to SIXTY)

        val reported = reportedJournals(tenant)
        assertEquals(setOf(twoDebits, smallerLines, sixtyCredit), reported)
        assertTrue(sound !in reported, "the balanced journal is not a finding")
    }

    @Test
    fun `a header with no lines or too few is refused at commit, and reported when planted`() {
        val tenant = fixture.createTenant("attack-undercount")
        assertRefusedAtCommit { attempt(tenant) }
        assertRefusedAtCommit { attempt(tenant, lineCount = 2, "DEBIT" to HUNDRED) }
        // Two balanced lines under a header that declares three: the money agrees, the count does
        // not, and only the count tells it from a sound journal.
        assertRefusedAtCommit {
            attempt(tenant, lineCount = 3, "DEBIT" to HUNDRED, "CREDIT" to HUNDRED)
        }
        assertEquals(emptySet(), journalsOf(tenant))

        val empty = journal(tenant, lineCount = 2)
        val underCount = journal(tenant, lineCount = 2, "DEBIT" to HUNDRED)
        val overDeclared = journal(tenant, lineCount = 3, "DEBIT" to HUNDRED, "CREDIT" to HUNDRED)

        assertEquals(0, linesOf(empty))
        assertEquals(setOf(empty, underCount, overDeclared), reportedJournals(tenant))

        val rows = proofs.headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END)
        assertEquals(
            listOf(0L, 1L, 2L),
            rows.sortedBy { it["entry_number"] as Long }.map { it["present_lines"] },
            "the proof says how many lines each header actually holds",
        )
    }

    @Test
    fun `the commit-time check cannot be moved out of the way by the application`() {
        // SET CONSTRAINTS ... IMMEDIATE only moves the check to the end of the statement, where a
        // header without its lines fails at once; and the trigger itself is the owner's to
        // disable, which V42 keeps from the application.
        val tenant = fixture.createTenant("attack-immediate")
        val failure =
            assertFailsWith<DataIntegrityViolationException> {
                fixture.inTransaction { journal ->
                    dsl.execute("SET CONSTRAINTS $BALANCE_TRIGGER IMMEDIATE")
                    journal.insertJournalEntry(tenant)
                }
            }
        assertBalanceRefusal(failure)
        assertPrivilegeRefused("disabling the commit-time balance check") {
            dsl.execute("ALTER TABLE public.journal_entry DISABLE TRIGGER $BALANCE_TRIGGER")
        }
        assertEquals(emptySet(), journalsOf(tenant))
    }

    // ---- late append ----------------------------------------------------------------------------

    @Test
    fun `a line appended beyond the declared count is refused by the line-count constraint`() {
        val tenant = fixture.createTenant("attack-late-append")
        val journalId = fixture.insertBalancedJournal(tenant)

        assertViolates("chk_journal_line_number_within_count") {
            fixture.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 3,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
        }
        // The same append claiming a count of its own is the agreement key's.
        assertViolates(AGREEMENT_KEY) {
            fixture.insertJournalLine(
                tenant,
                journalId,
                lineNumber = 3,
                entryLineCount = 3,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
            )
        }

        assertEquals(2, linesOf(journalId))
        assertEquals(emptySet(), reportedJournals(tenant), "nothing was appended to report")
    }

    @Test
    fun `a raised line_count is refused for the application and for the owner`() {
        // V13's limit (a), closed by V50: the count a line carries is part of the agreement key,
        // so raising the header's under its lines is refused for every role, the owner included.
        // V42 already keeps UPDATE on journal_entry from the application.
        val tenant = fixture.createTenant("attack-raised-count")
        val journalId = fixture.insertBalancedJournal(tenant)

        assertPrivilegeRefused("raising line_count") {
            dsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.LINE_COUNT, 3)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertViolates(AGREEMENT_KEY) {
            owner
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.LINE_COUNT, 3)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }

        assertEquals(2, linesOf(journalId))
        assertEquals(emptySet(), reportedJournals(tenant))
    }

    @Test
    fun `an under-count journal the owner plants can be completed later, and is reported`() {
        // The other half of the same limit, recorded because INV-5's wording once read stronger.
        // Since V46 the application cannot commit a header declaring two lines and holding one;
        // the owner, skipping every trigger, can. A LATER transaction of the application may then
        // supply the second line - V46 fires on a new header, not on a line - and once it does the
        // journal is indistinguishable from a sound one. The proof reports the window in between.
        val tenant = fixture.createTenant("attack-completion")
        val journalId = journal(tenant, lineCount = 2, "DEBIT" to HUNDRED)
        assertEquals(setOf(journalId), reportedJournals(tenant))

        fixture.insertJournalLine(
            tenant,
            journalId,
            lineNumber = 2,
            glAccountId = tenant.creditAccountId,
            direction = "CREDIT",
        )

        assertEquals(emptySet(), reportedJournals(tenant))
    }

    // ---- drift after the fact -------------------------------------------------------------------

    @Test
    fun `the agreement columns cannot be changed on either side once a journal has lines`() {
        // A consequence of the key rather than a claim of immutability: a header's period, date,
        // functional currency or branch cannot move out from under its lines (since V48 not its
        // transaction currency, which the engine and the proof check), nor a line's from under
        // its header, because the key would then name no row. The application cannot attempt
        // either (V42); the key is proved against the owner, which no REVOKE binds.
        val tenant = fixture.createTenant("attack-drift")
        val nextPeriod = fixture.insertNextPeriod(tenant)
        val journalId = fixture.insertBalancedJournal(tenant)

        assertPrivilegeRefused("moving a header's posting date") {
            dsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.POSTING_DATE, PERIOD_DAY.minusDays(1))
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertViolates(AGREEMENT_KEY) {
            owner
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.POSTING_DATE, PERIOD_DAY.minusDays(1))
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertViolates(AGREEMENT_KEY) {
            owner
                .update(JOURNAL_ENTRY)
                .setNull(JOURNAL_ENTRY.BRANCH_ID)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        assertViolates(AGREEMENT_KEY) {
            owner
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.FISCAL_PERIOD_ID, nextPeriod)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .execute()
        }
        assertEquals(emptySet(), reportedJournals(tenant), "every refused change left no trace")
    }

    @Test
    fun `a rewritten total or entry number is the owner's alone and reported by the proofs`() {
        // What the key does NOT hold: the totals and the entry number are not part of it. V42
        // refuses the application the rewrite; the owner can still make it, and the proofs are
        // the detectors, one per rewrite.
        val tenant = fixture.createTenant("attack-rewrite")
        fixture.insertJournalCounter(tenant.organisationId, nextValue = 2)
        val journalId = fixture.insertBalancedJournal(tenant)
        assertEquals(emptyList(), proofs.numberingCounter(tenant.organisationId))

        assertPrivilegeRefused("rewriting an entry number") {
            dsl
                .update(JOURNAL_ENTRY)
                .set(JOURNAL_ENTRY.ENTRY_NUMBER, 999L)
                .where(JOURNAL_ENTRY.ID.eq(journalId))
                .execute()
        }
        owner
            .update(JOURNAL_ENTRY)
            .set(JOURNAL_ENTRY.TOTAL_DEBIT_FUNCTIONAL, FIVE)
            .set(JOURNAL_ENTRY.TOTAL_CREDIT_FUNCTIONAL, FIVE)
            .set(JOURNAL_ENTRY.ENTRY_NUMBER, 999L)
            .where(JOURNAL_ENTRY.ID.eq(journalId))
            .execute()

        assertEquals(setOf(journalId), reportedJournals(tenant))
        assertEquals(1, proofs.numberingCounter(tenant.organisationId).size)
        assertEquals(1, proofs.numberingGaps(tenant.organisationId).size)
    }

    // ---- rewrites of a committed journal's lines ------------------------------------------------

    @Test
    fun `a line moved to another journal is the owner's alone and reported on both journals`() {
        // The agreement key names a header, not a particular one: a line whose period, date,
        // currencies and branch match another journal's can be pointed at it. V42 refuses the
        // application the UPDATE. The owner is stopped by the line-count CHECK while the target is
        // full (V50: a line must be numbered within its own declared count), so the plant that
        // the proof must find is made with every trigger skipped, the foreign key's included, by
        // raising the target's declared count under its lines and moving the line in as its third.
        val tenant = fixture.createTenant("attack-move-line")
        val source = fixture.insertBalancedJournal(tenant)
        val target = fixture.insertBalancedJournal(tenant)
        val moved = lineId(source, lineNumber = 2)
        assertEquals(emptySet(), reportedJournals(tenant), "both journals start sound")

        assertPrivilegeRefused("moving a line to another journal") {
            dsl
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.JOURNAL_ENTRY_ID, target)
                .set(JOURNAL_LINE.LINE_NUMBER, 3)
                .where(JOURNAL_LINE.ID.eq(moved))
                .execute()
        }
        assertEquals(emptySet(), reportedJournals(tenant), "the refused move left no trace")

        assertViolates("chk_journal_line_number_within_count") {
            owner
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.JOURNAL_ENTRY_ID, target)
                .set(JOURNAL_LINE.LINE_NUMBER, 3)
                .where(JOURNAL_LINE.ID.eq(moved))
                .execute()
        }
        assertViolates(AGREEMENT_KEY) {
            owner
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.JOURNAL_ENTRY_ID, target)
                .set(JOURNAL_LINE.LINE_NUMBER, 3)
                .set(JOURNAL_LINE.ENTRY_LINE_COUNT, 3)
                .where(JOURNAL_LINE.ID.eq(moved))
                .execute()
        }
        assertEquals(
            emptySet(),
            reportedJournals(tenant),
            "the owner's refused moves left no trace",
        )

        plantMoveOfThirdLine(target, moved)

        assertEquals(1, linesOf(source))
        assertEquals(3, linesOf(target))
        assertEquals(setOf(source, target), reportedJournals(tenant))
    }

    @Test
    fun `a flipped line direction is the owner's alone and reported by the proof`() {
        val tenant = fixture.createTenant("attack-flip-direction")
        val journalId = fixture.insertBalancedJournal(tenant)
        val flipped = lineId(journalId, lineNumber = 1)

        assertPrivilegeRefused("flipping a line's direction") {
            dsl
                .update(JOURNAL_LINE)
                .set(JOURNAL_LINE.DIRECTION, "CREDIT")
                .where(JOURNAL_LINE.ID.eq(flipped))
                .execute()
        }
        assertEquals(emptySet(), reportedJournals(tenant), "the refused flip left no trace")

        owner
            .update(JOURNAL_LINE)
            .set(JOURNAL_LINE.DIRECTION, "CREDIT")
            .where(JOURNAL_LINE.ID.eq(flipped))
            .execute()

        assertEquals(2, linesOf(journalId), "the count did not move; the sums did")
        assertEquals(setOf(journalId), reportedJournals(tenant))
    }

    @Test
    fun `a deleted line is the owner's alone and reported by the proof`() {
        val tenant = fixture.createTenant("attack-delete-line")
        val journalId = fixture.insertBalancedJournal(tenant)
        val deleted = lineId(journalId, lineNumber = 2)

        assertPrivilegeRefused("deleting a line") {
            dsl.deleteFrom(JOURNAL_LINE).where(JOURNAL_LINE.ID.eq(deleted)).execute()
        }
        assertEquals(2, linesOf(journalId), "the refused delete removed nothing")
        assertEquals(emptySet(), reportedJournals(tenant))

        owner.deleteFrom(JOURNAL_LINE).where(JOURNAL_LINE.ID.eq(deleted)).execute()

        assertEquals(1, linesOf(journalId))
        assertEquals(setOf(journalId), reportedJournals(tenant))
    }

    // ---- helpers --------------------------------------------------------------------------------

    /**
     * The plant leaves no declared constraint broken, so it commits nothing a later test in the
     * shared database could trip over: the target's header, its lines' copies and the moved line
     * all declare three lines, and the moved line is the target's third. What the plant defeats is
     * only V46's commit-time sums (a trigger), which is what the proof reads.
     */
    private fun plantMoveOfThirdLine(
        target: UUID,
        moved: UUID,
    ) {
        JournalSchemaFixture.plantBypassingTriggers(owner) { planter ->
            planter.withDsl { planting ->
                planting
                    .update(JOURNAL_ENTRY)
                    .set(JOURNAL_ENTRY.LINE_COUNT, 3)
                    .where(JOURNAL_ENTRY.ID.eq(target))
                    .execute()
                planting
                    .update(JOURNAL_LINE)
                    .set(JOURNAL_LINE.ENTRY_LINE_COUNT, 3)
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(target))
                    .execute()
                planting
                    .update(JOURNAL_LINE)
                    .set(JOURNAL_LINE.JOURNAL_ENTRY_ID, target)
                    .set(JOURNAL_LINE.LINE_NUMBER, 3)
                    .set(JOURNAL_LINE.ENTRY_LINE_COUNT, 3)
                    .where(JOURNAL_LINE.ID.eq(moved))
                    .execute()
            }
        }
    }

    /** The ids of the journals the header-versus-lines proof reports for the scenario's month. */
    private fun reportedJournals(tenant: Tenant): Set<UUID> =
        proofs
            .headerVersusLines(tenant.organisationId, MONTH_START, MONTH_END)
            .map { it["journal_entry_id"] as UUID }
            .toSet()

    /**
     * A journal whose header always says 100 / 100 over [lines] written as given: the shape of a
     * header and lines that disagree, committed.
     */
    private fun journal(
        tenant: Tenant,
        vararg lines: Pair<String, BigDecimal>,
    ): UUID = journal(tenant, lines.size, *lines)

    /** As above, with the line count the header declares given rather than counted. */
    private fun journal(
        tenant: Tenant,
        lineCount: Int,
        vararg lines: Pair<String, BigDecimal>,
    ): UUID =
        JournalSchemaFixture.plantBypassingTriggers(owner) { planter ->
            write(planter, tenant, lineCount, lines)
        }

    /** The same journal written by the application, in one transaction: what V46 refuses. */
    private fun attempt(
        tenant: Tenant,
        vararg lines: Pair<String, BigDecimal>,
    ): UUID = attempt(tenant, lines.size.coerceAtLeast(2), *lines)

    private fun attempt(
        tenant: Tenant,
        lineCount: Int,
        vararg lines: Pair<String, BigDecimal>,
    ): UUID = fixture.inTransaction { journal -> write(journal, tenant, lineCount, lines) }

    private fun write(
        writer: JournalSchemaFixture,
        tenant: Tenant,
        lineCount: Int,
        lines: Array<out Pair<String, BigDecimal>>,
    ): UUID {
        val journalId = writer.insertJournalEntry(tenant, lineCount = lineCount)
        lines.forEachIndexed { index, (direction, amount) ->
            writer.insertJournalLine(
                tenant,
                journalId,
                lineNumber = index + 1,
                glAccountId =
                    if (direction == "DEBIT") tenant.debitAccountId else tenant.creditAccountId,
                direction = direction,
                amount = amount,
            )
        }
        return journalId
    }

    /** A savepoint around [block], so a refused statement leaves the scenario's transaction up. */
    private fun savepoint(
        journal: JournalSchemaFixture,
        block: (JournalSchemaFixture) -> Unit,
    ) = journal.inTransaction(block)

    private fun assertRefusedAtCommit(block: () -> Unit) {
        assertBalanceRefusal(assertFailsWith<DataIntegrityViolationException> { block() })
    }

    private fun assertBalanceRefusal(failure: DataIntegrityViolationException) {
        val cause = failure.mostSpecificCause
        assertEquals("23514", (cause as? SQLException)?.sqlState, "check_violation: $cause")
        assertTrue(
            cause.message.orEmpty().contains("does not agree with its lines at commit"),
            "the commit-time balance check, not another constraint: ${cause.message}",
        )
    }

    private fun journalsOf(tenant: Tenant): Set<UUID> =
        dsl
            .select(JOURNAL_ENTRY.ID)
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
            .fetchSet(JOURNAL_ENTRY.ID)
            .filterNotNull()
            .toSet()

    private fun lineId(
        journalId: UUID,
        lineNumber: Int,
    ): UUID =
        requireNotNull(
            owner
                .select(JOURNAL_LINE.ID)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))
                .and(JOURNAL_LINE.LINE_NUMBER.eq(lineNumber))
                .fetchOne(JOURNAL_LINE.ID),
        )

    private fun linesOf(journalId: UUID): Int =
        dsl.fetchCount(JOURNAL_LINE, JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journalId))

    private companion object {
        const val AGREEMENT_KEY = "fk_journal_line_entry_agreement"

        /** `V48`'s key from a line to its account and the account's currency. */
        const val ACCOUNT_CURRENCY_KEY = "fk_journal_line_account_currency"

        /** A 10 USD line at 130, in the functional currency. */
        val USD_LINE_FUNCTIONAL = BigDecimal("1300.000000")

        /** `V46`'s deferred constraint trigger, which is also the constraint's name. */
        const val BALANCE_TRIGGER = "trg_journal_entry_balanced"
        const val IDENTITY_CHECK = "chk_journal_line_same_currency_identity"

        val NIL_UUID: UUID = UUID(0L, 0L)
        val HUNDRED: BigDecimal = BigDecimal("100.000000")
        val SIXTY: BigDecimal = BigDecimal("60.000000")
        val FIVE: BigDecimal = BigDecimal("5.000000")

        val MONTH_START: LocalDate = PERIOD_DAY.withDayOfMonth(1)
        val MONTH_END: LocalDate = PERIOD_DAY.withDayOfMonth(PERIOD_DAY.lengthOfMonth())
    }
}
