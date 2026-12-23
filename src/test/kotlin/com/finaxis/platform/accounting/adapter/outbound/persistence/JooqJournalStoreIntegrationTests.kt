package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two batched lineage reads of `JooqJournalStore`, executed against real rows (#96).
 *
 * `PostingLineageServiceTests` proves the service asks for a page's journals and lines once each;
 * nothing there can prove that the SQL those two calls become answers the same question the
 * per-item reads answered. Three things only PostgreSQL can say: that the entry map is keyed by
 * the *request* and holds its primary, the lowest entry number; that a
 * `GROUP BY` over returned rows omits a journal with no lines rather than mapping it to an empty
 * list; and that both reads are filtered on `organisation_id` in their own right, so an id
 * belonging to another tenant answers nothing rather than leaking a row.
 *
 * Rows are inserted through [JournalSchemaFixture] rather than the posting engine, because the
 * shapes worth reading back - a request that never produced a journal, a journal with no lines -
 * are exactly the ones the engine refuses to create.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqJournalStoreIntegrationTests(
    private val journals: JournalReadStore,
    dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `the batched entry read keys by posting request and omits a request with no journal`() {
        val tenant = fixture.createTenant("batch-entries")
        // Read inside one rolled-back transaction: since V46 a header commits only with its lines.
        fixture.inRolledBackTransaction {
            val posted =
                fixture.insertPostingRequest(
                    tenant.organisationId,
                    sourceReference = "R-1",
                )
            val journalId = fixture.insertJournalEntry(tenant, postingRequestId = posted)
            val pending =
                fixture.insertPostingRequest(
                    tenant.organisationId,
                    sourceReference = "R-2",
                    status = "PENDING",
                )

            val entries =
                journals.findJournalEntriesForRequests(
                    tenant.organisationId,
                    listOf(posted, pending),
                )

            assertEquals(
                setOf(posted),
                entries.keys,
                "the map is keyed by the request that produced the journal, and a request " +
                    "that has produced none is absent - a caller reading an absent key gets no " +
                    "journal, which is what a still-pending request means",
            )
            assertEquals(
                journalId,
                entries.getValue(posted).id,
                "the value is the journal of that request, not of whichever row came back first",
            )
            assertEquals(
                posted,
                entries.getValue(posted).postingRequestId,
                "the key and the view's own request id have to agree, or the join is wrong",
            )
        }
    }

    @Test
    fun `a tenant whose journals are openings and their reversals has nothing outside openings`() {
        // ADR 0061 D5 and #520: the opening check reads what the tenant has posted besides its
        // openings. A reversal of an opening is itself an opening's, so it does not count either.
        val tenant = fixture.createTenant("openings-only")
        fixture.inRolledBackTransaction {
            val opening = fixture.insertJournalEntry(tenant, entryType = "OPENING")
            fixture.insertJournalEntry(
                tenant,
                entryType = "REVERSAL",
                reversesJournalEntryId = opening,
            )

            assertEquals(false, journals.existsOutsideOpenings(tenant.organisationId))
        }
    }

    @Test
    fun `a standard journal, or a reversal of one, is outside openings`() {
        val tenant = fixture.createTenant("standard-beside-opening")
        fixture.inRolledBackTransaction {
            fixture.insertJournalEntry(tenant, entryType = "OPENING")
            val standard = fixture.insertJournalEntry(tenant, entryType = "STANDARD")
            assertEquals(true, journals.existsOutsideOpenings(tenant.organisationId))

            fixture.insertJournalEntry(
                tenant,
                entryType = "REVERSAL",
                reversesJournalEntryId = standard,
            )
            assertEquals(true, journals.existsOutsideOpenings(tenant.organisationId))
        }
    }

    /**
     * PST-21 (#398): the forward lineage reads answer from the backward columns, by tenant: the
     * replacement of a corrected request and the reversal of a journal, nothing for an untouched
     * one, and nothing for another tenant. `AccountingQueryPlanTests` proves the plans use the
     * unique indexes on those columns.
     */
    @Test
    fun `the forward lineage reads answer from the backward columns, within the tenant`() {
        val tenant = fixture.createTenant("forward-lineage")
        val other = fixture.createTenant("forward-lineage-other")
        // Read inside one rolled-back transaction: since V46 a header commits only with its lines.
        fixture.inRolledBackTransaction {
            val corrected =
                fixture.insertPostingRequest(
                    tenant.organisationId,
                    sourceReference = "C-1",
                )
            val original = fixture.insertJournalEntry(tenant, postingRequestId = corrected)
            val reversal =
                fixture.insertJournalEntry(
                    tenant,
                    entryType = "REVERSAL",
                    reversesJournalEntryId = original,
                )
            val replacement =
                fixture.insertPostingRequest(
                    tenant.organisationId,
                    sourceReference = "C-1-fixed",
                    correctsPostingRequestId = corrected,
                )
            val untouched =
                fixture.insertPostingRequest(
                    tenant.organisationId,
                    sourceReference = "U",
                )
            val untouchedJournal = fixture.insertJournalEntry(tenant, postingRequestId = untouched)

            assertEquals(
                mapOf(corrected to replacement),
                journals.findReplacementIds(tenant.organisationId, listOf(corrected, untouched)),
            )
            assertEquals(
                mapOf(original to reversal),
                journals.findReversalIds(tenant.organisationId, listOf(original, untouchedJournal)),
            )
            assertTrue(
                journals.findReplacementIds(other.organisationId, listOf(corrected)).isEmpty(),
            )
            assertTrue(journals.findReversalIds(other.organisationId, listOf(original)).isEmpty())
        }
    }

    @Test
    fun `the batched line read groups by journal in line order and omits an empty journal`() {
        val tenant = fixture.createTenant("batch-lines")
        // The empty journal cannot commit since V46, so the scenario is read inside one rolled-back
        // transaction, where the application sees its own rows.
        fixture.inRolledBackTransaction {
            // Declared counts, not the fixture's default of two: these journals really do hold
            // three lines, and a line numbered past its header's count is refused (V50). The empty
            // one keeps the default - it gets no lines.
            val debits = fixture.insertJournalEntry(tenant, lineCount = LINES_PER_JOURNAL)
            val credits = fixture.insertJournalEntry(tenant, lineCount = LINES_PER_JOURNAL)
            val empty = fixture.insertJournalEntry(tenant)
            // Inserted out of line order, and interleaved between the two journals, so that ordered
            // and correctly grouped rows are read back rather than stumbled into.
            listOf(3, 1, 2).forEach { number ->
                fixture.insertJournalLine(tenant, debits, lineNumber = number)
                fixture.insertJournalLine(
                    tenant,
                    credits,
                    lineNumber = number,
                    glAccountId = tenant.creditAccountId,
                    direction = "CREDIT",
                )
            }

            val lines =
                journals.findJournalLinesForEntries(
                    tenant.organisationId,
                    listOf(debits, credits, empty),
                )

            assertEquals(
                setOf(debits, credits),
                lines.keys,
                "a journal with no lines is absent from the grouping, not mapped to an empty " +
                    "list; a caller that reads it back as no lines is reading an absent key",
            )
            assertEquals(
                listOf(listOf(1, 2, 3), listOf(1, 2, 3)),
                listOf(debits, credits).map { id -> lines.getValue(id).map { it.lineNumber } },
                "each group arrives in ascending line_number, which is what the ORDER BY on " +
                    "(journal_entry_id, line_number) is for",
            )
            assertEquals(
                listOf(
                    List(LINES_PER_JOURNAL) { tenant.debitAccountId },
                    List(LINES_PER_JOURNAL) { tenant.creditAccountId },
                ),
                listOf(debits, credits).map { id -> lines.getValue(id).map { it.accountId } },
                "a group holds only its own journal's lines; interleaved inserts must not bleed " +
                    "one journal's lines into another's",
            )
            assertEquals(
                lines.getValue(debits),
                journals.findJournalLines(tenant.organisationId, debits),
                "the single-journal read is the one-element case of the batch, so the two cannot " +
                    "answer differently",
            )
        }
    }

    @Test
    fun `neither batched read answers for an id another tenant owns`() {
        val owner = fixture.createTenant("batch-owner")
        val other = fixture.createTenant("batch-other")
        // Read inside one rolled-back transaction: since V46 a header commits only with its lines.
        fixture.inRolledBackTransaction {
            val request = fixture.insertPostingRequest(owner.organisationId)
            val journalId = fixture.insertJournalEntry(owner, postingRequestId = request)
            fixture.insertJournalLine(owner, journalId)

            assertTrue(
                journals
                    .findJournalEntriesForRequests(other.organisationId, listOf(request))
                    .isEmpty(),
                "a journal is reachable only through the organisation that owns it; an id " +
                    "guessed or carried over from another tenant must answer nothing",
            )
            assertTrue(
                journals
                    .findJournalLinesForEntries(other.organisationId, listOf(journalId))
                    .isEmpty(),
                "journal_line is filtered on its own organisation_id, not trusted to be safe " +
                    "because its header was checked somewhere else",
            )
            assertEquals(
                listOf(setOf(request), setOf(journalId)),
                listOf(
                    journals
                        .findJournalEntriesForRequests(
                            owner.organisationId,
                            listOf(request),
                        ).keys,
                    journals
                        .findJournalLinesForEntries(
                            owner.organisationId,
                            listOf(journalId),
                        ).keys,
                ),
                "the owner still reads its own rows, so the two refusals above are isolation and " +
                    "not a predicate that returns nothing for everybody",
            )
        }
    }

    @Test
    fun `an empty collection of ids is answered without going to the database`() {
        val tenant = fixture.createTenant("batch-empty")
        fixture.insertBalancedJournal(tenant)

        assertTrue(
            journals.findJournalEntriesForRequests(tenant.organisationId, emptyList()).isEmpty(),
            "a page with no requests has no journals to fetch, so the read is skipped rather " +
                "than sent as a predicate over an empty list",
        )
        assertTrue(
            journals.findJournalLinesForEntries(tenant.organisationId, emptyList()).isEmpty(),
            "and a page whose requests produced no journal at all has no lines to fetch either",
        )
    }

    private companion object {
        /** Lines seeded per journal in the grouping test. */
        const val LINES_PER_JOURNAL = 3
    }
}
