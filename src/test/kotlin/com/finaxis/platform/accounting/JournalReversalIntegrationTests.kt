package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.PostingMeterReads
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Reversal against PostgreSQL through the production wiring (issue #43).
 *
 * The original is posted by the bootstrap maker and reversed by a per-tenant checker who holds
 * `journal.reverse`, because the control under test is that the poster cannot reverse their own
 * journal. Every reversal is proved to leave the original rows byte-for-byte unchanged.
 *
 * This class holds what a reversal writes: its lines, audit row, branch, atomicity and the
 * correction that follows it. [JournalReversalAtMostOnceIntegrationTests] holds the at-most-once
 * scenarios and [JournalReversalControlsIntegrationTests] the refusals.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class JournalReversalIntegrationTests(
    private val postingService: PostingService,
    private val reversals: JournalReversalService,
    private val postings: PostingTransactionBoundary,
    private val journals: JournalReadStore,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    private val meterRegistry: MeterRegistry,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            postings,
        )

    @Test
    fun `a reversal records posted with entry_type REVERSAL and no rejection`() {
        val tenant = fx.provisionTenant("reversal-posted-meter")
        val original = fx.postOriginal(tenant)
        val posted = PostingMeterReads.attempts(meterRegistry, "reversal", "posted")
        val rejected = PostingMeterReads.attempts(meterRegistry, "reversal", "rejected")
        val refused = PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused")

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(fx.command(tenant, original.journalEntryId, reason = "Undo"))
        }

        assertEquals(posted + 1, PostingMeterReads.attempts(meterRegistry, "reversal", "posted"))
        assertEquals(rejected, PostingMeterReads.attempts(meterRegistry, "reversal", "rejected"))
        assertEquals(
            refused,
            PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused"),
        )
    }

    @Test
    fun `a reversal exactly offsets the original and leaves its rows untouched`() {
        val tenant = fx.provisionTenant("reversal-offsets")
        val original = fx.postOriginal(tenant, debit = "1250.50")
        val originalRows = fx.rowsOf(tenant, original.journalEntryId)

        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Mis-keyed"),
                )
            }

        val header =
            assertNotNull(journals.findJournalEntry(tenant.organisationId, reversal.journalEntryId))
        assertEquals(JournalEntryType.REVERSAL, header.entryType)
        assertEquals(original.journalEntryId, header.reversesJournalEntryId)
        assertEquals(BigDecimal("1250.500000"), header.totalDebitFunctional)
        assertEquals("Mis-keyed", header.narrative)
        val originalLines =
            journals.findJournalLines(tenant.organisationId, original.journalEntryId)
        val reversalLines =
            journals.findJournalLines(tenant.organisationId, reversal.journalEntryId)
        assertEquals(originalLines.map { it.accountId }, reversalLines.map { it.accountId })
        assertEquals(
            originalLines.map { it.amount },
            reversalLines.map { it.amount },
            "same positive amounts",
        )
        assertEquals(
            listOf(PostingSide.CREDIT, PostingSide.DEBIT),
            reversalLines.map { it.side },
            "sides flipped, never negative amounts",
        )
        assertEquals(
            originalLines.map { it.subledgerReference },
            reversalLines.map { it.subledgerReference },
        )
        assertEquals(
            originalRows,
            fx.rowsOf(tenant, original.journalEntryId),
            "posted history is never rewritten",
        )
        assertEquals(
            BigDecimal.ZERO.setScale(6),
            dsl
                .select(
                    org.jooq.impl.DSL
                        .sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT),
                ).from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(tenant.debitAccountId))
                .fetchOne(0, BigDecimal::class.java),
            "the account nets to zero while both turnovers remain visible",
        )
    }

    @Test
    fun `a reversed position nets to zero under the key the drill-down reads`() {
        val tenant = fx.provisionTenant("reversal-subledger-module")
        val original = fx.postOriginal(tenant, debit = "400.00")

        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(tenant, original.journalEntryId, reason = "Mis-keyed"),
            )
        }

        // Q6 reads `idx_journal_line_subledger`, keyed on (organisation_id, source_module,
        // subledger_reference) - the module that OWNS the position, not the one that requested the
        // posting. A reversal is requested by accounting while its legs move a product module's
        // position, so taking the requester's module would file the credit that cancels this
        // position under `accounting`: the drill-down would show an open debit for a position the
        // ledger has closed, while the control account's total still agreed. That is the worse
        // failure of the two, because it looks right in aggregate.
        assertEquals(
            2,
            linesForPosition(tenant, "savings", SUBLEDGER_POSITION),
            "both halves of the position sit under the owning module's key",
        )
        assertEquals(
            0,
            linesForPosition(tenant, "accounting", SUBLEDGER_POSITION),
            "and none under the module that merely requested the reversal",
        )
        assertEquals(
            BigDecimal.ZERO.setScale(FUNCTIONAL_SCALE),
            signedTotalForPosition(tenant, "savings", SUBLEDGER_POSITION),
            "so the drill-down shows the position closed, exactly as the ledger has it",
        )
    }

    @Test
    fun `a reversal is audited with the actor and the reason's length, never its text`() {
        val tenant = fx.provisionTenant("reversal-audit")
        val original = fx.postOriginal(tenant)

        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Duplicate deposit"),
                )
            }

        val audit =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(AUDIT_EVENT.ACTION.eq("journal.reverse"))
                .fetchOne()
        assertNotNull(audit)
        assertEquals(tenant.checker, audit.actorUserId)
        assertEquals(original.journalEntryId.toString(), audit.entityId?.toString())
        assertTrue(audit.metadataJsonb.toString().contains(reversal.journalEntryId.toString()))
        assertTrue(Regex(""""reasonLength":\s*17""") in audit.metadataJsonb.toString())
        // The reason is the reversal journal's own narrative, which journal.view reads; the trail
        // that audit.view reads holds none of it (#366).
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "Duplicate deposit")
    }

    @Test
    fun `a refused reversal leaves nothing behind`() {
        val tenant = fx.provisionTenant("reversal-atomic")
        val original = fx.postOriginal(tenant)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                    FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        "journal.reverse",
                        "SUCCESS",
                    ),
                ),
            )

        // The harness's own `TransactionTemplate` can no longer carry this. `PostingService`'s
        // `reverse` opens the boundary's `SERIALIZABLE` transaction and refuses to run inside a
        // caller's, so wrapping it in `assertRollsBackAtomically(IllegalStateException::class)`
        // would have gone green on the boundary's `check` firing before a reversal existed at all -
        // a probe reading "unchanged" because nothing was ever attempted. The failure is injected
        // where it belongs instead: inside the transaction the boundary owns, beside
        // `JournalReversalService.reverse`, which is `MANDATORY` and joins it. The message is
        // asserted for the same reason, so this can never again pass on a refusal to start.
        val before = harness.snapshot()
        val failure =
            assertFailsWith<IllegalStateException> {
                fx.inContext(tenant, tenant.checker) {
                    postings.execute<Unit>("A reversal that fails after it is written") {
                        reversals.reverse(
                            fx.command(tenant, original.journalEntryId, reason = "Then fail"),
                        )
                        error(SIMULATED_POST_REVERSAL_FAILURE)
                    }
                }
            }
        assertEquals(
            SIMULATED_POST_REVERSAL_FAILURE,
            failure.message,
            "the rollback must be the injected failure's, never the boundary refusing to nest",
        )
        assertEquals(
            before,
            harness.snapshot(),
            "every durable effect of the reversal rolled back with the transaction that wrote it",
        )
    }

    @Test
    fun `a correction is a reversal followed by a fresh posting that names what it corrects`() {
        val tenant = fx.provisionTenant("reversal-correction")
        val original = fx.postOriginal(tenant, debit = "100.00")
        fx.inContext(tenant, tenant.checker) {
            postingService.reverse(
                fx.command(tenant, original.journalEntryId, reason = "Wrong amount"),
            )
        }

        val replacement =
            fx.inContext(tenant, JournalReversalFixture.MAKER) {
                postings.execute("Posting a correction") {
                    fx.postExplicit(
                        tenant,
                        "dep-corrected",
                        debit = "110.00",
                        corrects = original.postingRequestId,
                    )
                }
            }

        assertEquals(
            original.postingRequestId,
            dsl
                .select(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID)
                .from(POSTING_REQUEST)
                .where(POSTING_REQUEST.ID.eq(replacement.postingRequestId))
                .fetchOne(POSTING_REQUEST.CORRECTS_POSTING_REQUEST_ID),
        )
        assertEquals(
            listOf("STANDARD", "REVERSAL", "STANDARD"),
            dsl
                .select(JOURNAL_ENTRY.ENTRY_TYPE)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
                .fetch(JOURNAL_ENTRY.ENTRY_TYPE),
            "three ordinary immutable journals, numbered without a gap",
        )
    }

    @Test
    fun `a reversal is booked to the original's branch, and only from that branch`() {
        val tenant = fx.provisionTenant("reversal-branch")
        val original = fx.postOriginal(tenant)

        // A checker who has not selected the original's branch is refused, rather than having the
        // reversal silently re-attributed to whatever branch they are in.
        val mismatch =
            assertFailsWith<ForbiddenOperationException> {
                fx.atTenantLevel(tenant, tenant.checker) {
                    postingService.reverse(
                        ReversePostingCommand(
                            context =
                                AccountingContext(tenant.organisationId, null, tenant.checker),
                            originalJournalEntryId = original.journalEntryId,
                            reason = "From head office",
                            dates = PostingDateRequest(),
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.REVERSAL_BRANCH_MISMATCH, mismatch.code)
        assertEquals(0, fx.reversalsOf(tenant, original.journalEntryId))

        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Wrong branch"),
                )
            }

        assertEquals(
            listOf(tenant.branchId, tenant.branchId),
            dsl
                .select(JOURNAL_ENTRY.BRANCH_ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId))
                .orderBy(JOURNAL_ENTRY.ENTRY_NUMBER)
                .fetch(JOURNAL_ENTRY.BRANCH_ID),
            "the reversal lands in the ledger the original moved",
        )
        assertEquals(
            listOf(tenant.branchId, tenant.branchId, tenant.branchId, tenant.branchId),
            dsl
                .select(JOURNAL_LINE.BRANCH_ID)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
                .fetch(JOURNAL_LINE.BRANCH_ID),
            "and so does every mirrored line",
        )
        assertNotNull(reversal.journalEntryId)
    }

    /** How many journal lines the Q6 drill-down key returns for one position. */
    private fun linesForPosition(
        tenant: JournalReversalFixture.Tenant,
        sourceModule: String,
        position: String,
    ) = dsl.fetchCount(
        JOURNAL_LINE,
        JOURNAL_LINE.ORGANISATION_ID
            .eq(tenant.organisationId)
            .and(JOURNAL_LINE.SOURCE_MODULE.eq(sourceModule))
            .and(JOURNAL_LINE.SUBLEDGER_REFERENCE.eq(position)),
    )

    /** The signed functional total of those lines, which a closed position leaves at zero. */
    private fun signedTotalForPosition(
        tenant: JournalReversalFixture.Tenant,
        sourceModule: String,
        position: String,
    ) = dsl
        .select(
            org.jooq.impl.DSL
                .sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT),
        ).from(JOURNAL_LINE)
        .where(JOURNAL_LINE.ORGANISATION_ID.eq(tenant.organisationId))
        .and(JOURNAL_LINE.SOURCE_MODULE.eq(sourceModule))
        .and(JOURNAL_LINE.SUBLEDGER_REFERENCE.eq(position))
        .fetchOne(0, BigDecimal::class.java)

    private companion object {
        /** The position `JournalReversalFixture` puts on its credit leg. */
        const val SUBLEDGER_POSITION = "SAV-0001"

        /** `journal_line.functional_amount` is `NUMERIC(23, 6)`. */
        const val FUNCTIONAL_SCALE = 6

        /**
         * The injected failure's message, asserted so the atomicity scenario cannot go green on
         * `PostingTransactionBoundary`'s own `IllegalStateException` instead.
         */
        const val SIMULATED_POST_REVERSAL_FAILURE =
            "simulated failure after the reversal and its audit were written"
    }
}
