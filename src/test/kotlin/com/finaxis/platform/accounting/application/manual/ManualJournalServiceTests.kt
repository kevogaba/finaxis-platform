package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.AuthorityLimitGuard
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.FakeBusinessDateLookup
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.SerializablePostingTransaction
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.FakeManualJournalMakerResolver
import com.finaxis.platform.accounting.support.FakeManualJournalStore
import com.finaxis.platform.accounting.support.ManualJournalAccessKind
import com.finaxis.platform.accounting.support.MutableContextLookup
import com.finaxis.platform.accounting.support.NoTransitionEvents
import com.finaxis.platform.accounting.support.PostingEngineHarness
import com.finaxis.platform.accounting.support.RecordingAccountNames
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Authoring a manual journal: creating a draft, amending one, and reading one back.
 *
 * `ManualJournalPolicyTests` owns the arithmetic of a draft - the bounds, the blank, the scale, the
 * balance - and `ManualJournalIntegrationTests` owns the wiring and what the database enforces.
 * What is left, and what this suite is about, is the sequence the service imposes between its
 * collaborators while a journal is still the maker's: that the permission is checked before any row
 * is read, that every account a line names is looked up and looked up once, and that the row
 * version the maker prepared against is compared before a single line is replaced.
 *
 * Everything from the submission onwards - the checker, the posting, the terminal states - is
 * `ManualJournalApprovalServiceTests`, over the same [ManualJournalServiceTestFixture].
 */
class ManualJournalServiceTests : ManualJournalServiceTestFixture() {
    // ---- create -----------------------------------------------------------------------------

    @Test
    fun `a draft is created with its lines, its maker and a high-severity audit event`() {
        val created = service.create(CreateManualJournalCommand(actingAs(MAKER), content()))

        assertEquals(listOf(AccountingPermissions.JOURNAL_CREATE_MANUAL), permissions.checkedCodes)
        assertEquals(MAKER, permissions.checks.single().actorId)
        assertEquals(ORGANISATION, permissions.checks.single().organisationId)
        assertEquals(ManualJournalStatus.DRAFT, created.status)
        assertEquals(MAKER, created.createdBy)
        // The draft inherits the request's branch when the content names none.
        assertEquals(BRANCH, created.branchId)
        assertEquals(0L, created.rowVersion)
        assertNull(created.journalEntryId)
        assertEquals(listOf(1, 2), journals.lines.getValue(created.id).map { it.lineNumber })
        assertEquals(
            listOf(ManualJournalAccessKind.CREATE, ManualJournalAccessKind.REPLACE_LINES),
            journals.accesses.map { it.kind },
        )

        val audited = auditEvents.single()
        assertEquals(AccountingAuditActions.JOURNAL_CREATE_MANUAL, audited.action)
        assertEquals(AuditSeverity.HIGH, audited.severity)
        assertEquals(created.id.toString(), audited.resourceId)
        assertEquals(ORGANISATION.toString(), audited.tenantId)
        // The narrative and the external reference are free text that audit.view holders would
        // read without any accounting permission, in a row that is kept for seven years (#366):
        // the draft holds them, the audit row says only how long they are.
        assertNull(audited.reason)
        assertEquals(NARRATIVE.length, audited.metadata["narrativeLength"])
        assertEquals("ADV-4471".length, audited.metadata["externalReferenceLength"])
        assertEquals(
            setOf("narrativeLength", "externalReferenceLength"),
            audited.metadata.keys,
        )
        assertTrue(!audited.toString().contains(NARRATIVE), "the narrative is audited: $audited")
        assertTrue(!audited.toString().contains("ADV-4471"), "the reference is audited: $audited")
    }

    @Test
    fun `a creation refused by the permission guard touches neither store nor audit trail`() {
        permissions.refuse(AccountingPermissions.JOURNAL_CREATE_MANUAL)

        assertFailsWith<ForbiddenOperationException> {
            service.create(CreateManualJournalCommand(actingAs(MAKER), content()))
        }

        // The check is recorded, the reads that would have followed it are not: the guard runs
        // before the content is validated and before a single account is looked up.
        assertEquals(listOf(AccountingPermissions.JOURNAL_CREATE_MANUAL), permissions.checkedCodes)
        assertTrue(journals.accesses.isEmpty())
        assertTrue(accounts.lookups.isEmpty())
        assertTrue(auditEvents.isEmpty())
    }

    @Test
    fun `a draft naming a branch of its own is created and audited against that branch`() {
        val elsewhere = uuidV7()

        val created =
            service.create(
                CreateManualJournalCommand(actingAs(MAKER), content(branchId = elsewhere)),
            )

        assertEquals(elsewhere, created.branchId)
        // The audit event follows the journal's branch, not the session's.
        assertEquals(elsewhere.toString(), auditEvents.single().branchId)
    }

    @Test
    fun `a draft naming a branch outside the tenant is refused, on create and on amend`() {
        val foreign = uuidV7()
        tenantLookup.foreignBranches += foreign

        val created =
            assertFailsWith<InvalidOperationException> {
                service.create(
                    CreateManualJournalCommand(actingAs(MAKER), content(branchId = foreign)),
                )
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, created.code)

        val draft = seed()
        val amended =
            assertFailsWith<InvalidOperationException> {
                service.amend(
                    AmendManualJournalCommand(
                        context = actingAs(MAKER),
                        journalId = draft.id,
                        expectedRowVersion = draft.rowVersion,
                        content = content(branchId = foreign),
                    ),
                )
            }
        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, amended.code)
    }

    @Test
    fun `a line naming an account the tenant does not hold is refused before anything is stored`() {
        val unknown = uuidV7()

        val failure =
            assertFailsWith<InvalidOperationException> {
                service.create(
                    CreateManualJournalCommand(
                        actingAs(MAKER),
                        content(lines = balancedLines(debitAccount = unknown)),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
        assertTrue(journals.journals.isEmpty())
        assertTrue(journals.accesses.isEmpty())
        assertTrue(auditEvents.isEmpty())
    }

    @Test
    fun `an account that has not opted into manual posting, or is a control account, is refused`() {
        listOf(RULE_FED_ACCOUNT, CONTROL_ACCOUNT).forEach { accountId ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    service.create(
                        CreateManualJournalCommand(
                            actingAs(MAKER),
                            content(lines = balancedLines(debitAccount = accountId)),
                        ),
                    )
                }

            assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code, "account $accountId")
        }
        assertTrue(journals.journals.isEmpty())
    }

    @Test
    fun `an account named by several lines is locked once, in ascending id order`() {
        // A draft takes each account's shared lock before it names the account, in the order the
        // posting engine takes them, so a deactivation cannot land between the account being read
        // as postable and the draft that names it committing (#368). An unlocked read would let
        // the draft in beside a deactivation that already looked for drafts and found none.
        val fourLines =
            listOf(
                line(1, DEBIT_ACCOUNT, PostingSide.DEBIT, "6.00"),
                line(2, DEBIT_ACCOUNT, PostingSide.DEBIT, "4.00"),
                line(3, CREDIT_ACCOUNT, PostingSide.CREDIT, "7.00"),
                line(4, CREDIT_ACCOUNT, PostingSide.CREDIT, "3.00"),
            )

        service.create(CreateManualJournalCommand(actingAs(MAKER), content(lines = fourLines)))

        assertEquals(listOf(DEBIT_ACCOUNT, CREDIT_ACCOUNT).sorted(), accounts.locks)
        assertTrue(accounts.lookups.isEmpty(), "no unlocked read: ${accounts.lookups}")
    }

    @Test
    fun `an amendment locks the accounts its new lines name`() {
        val journal = seed(rowVersion = 2)

        service.amend(
            AmendManualJournalCommand(
                context = actingAs(MAKER),
                journalId = journal.id,
                expectedRowVersion = 2,
                content = content(lines = balancedLines(debit = "25.00")),
            ),
        )

        assertEquals(listOf(DEBIT_ACCOUNT, CREDIT_ACCOUNT).sorted(), accounts.locks)
        assertTrue(accounts.lookups.isEmpty(), "no unlocked read: ${accounts.lookups}")
    }

    // ---- amend ------------------------------------------------------------------------------

    @Test
    fun `an amendment prepared against a row version that has moved is a conflict`() {
        // The whole point of issue #109: the second maker editing from an earlier view is refused
        // rather than silently overwriting the first maker's header and every line of it.
        val journal = seed(rowVersion = 4)

        val stale =
            assertFailsWith<ConflictException> {
                service.amend(
                    AmendManualJournalCommand(
                        context = actingAs(MAKER),
                        journalId = journal.id,
                        expectedRowVersion = 3,
                        content =
                            content(
                                title = "Rewritten",
                                lines = balancedLines(debit = "99.00"),
                            ),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_STALE, stale.code)
        assertEquals(journal, journals.journals.getValue(journal.id))
        assertEquals(balancedLines(), journals.lines.getValue(journal.id))
        // Refused before validateContent and before any line is touched.
        assertTrue(
            journals.accesses.none {
                it.kind == ManualJournalAccessKind.REPLACE_LINES ||
                    it.kind == ManualJournalAccessKind.UPDATE_DRAFT
            },
        )
        assertTrue(auditEvents.isEmpty())
    }

    @Test
    fun `an amendment at the current version replaces header and lines and is audited`() {
        val journal = seed(rowVersion = 2)
        val replacement = balancedLines(debit = "25.00")

        val amended =
            service.amend(
                AmendManualJournalCommand(
                    context = actingAs(MAKER),
                    journalId = journal.id,
                    expectedRowVersion = 2,
                    content =
                        content(
                            title = "Restated",
                            externalReference = "MEMO-9",
                            lines = replacement,
                        ),
                ),
            )

        assertEquals("Restated", amended.title)
        assertEquals("MEMO-9", amended.externalReference)
        assertEquals(3L, amended.rowVersion)
        val stored = journals.lines.getValue(journal.id)
        assertEquals(
            replacement,
            stored.map { it.copy(functionalPerUnitRate = null, functionalAmount = null) },
        )
        // ADR 0050 decision 8: a line in the functional currency is stored converted at par.
        assertTrue(
            stored.all {
                it.functionalPerUnitRate!!.compareTo(BigDecimal.ONE) == 0 &&
                    it.functionalAmount!!.compareTo(it.amount) == 0
            },
            "$stored",
        )

        val audited = auditEvents.single()
        assertEquals(AccountingAuditActions.JOURNAL_AMEND_MANUAL, audited.action)
        assertEquals(AuditSeverity.HIGH, audited.severity)
        assertEquals(2L, audited.metadata["amendedFromRowVersion"])
        assertEquals(2, audited.metadata["lineCount"])
        assertNull(audited.reason)
        assertEquals("MEMO-9".length, audited.metadata["externalReferenceLength"])
        assertTrue(!audited.toString().contains("MEMO-9"), "the reference is audited: $audited")

        // #387: what the amendment replaced is kept, header and lines, before they are overwritten.
        val revision = journals.revisions.single()
        assertEquals(1, revision.revisionNumber)
        assertEquals(2L, revision.replacedRowVersion)
        assertEquals(journal.title, revision.title)
        assertEquals(journal.narrative, revision.narrative)
        assertEquals(balancedLines(), revision.lines, "the replaced lines, not the new ones")
        assertEquals(MAKER, revision.amendedBy)
        val kinds = journals.accesses.map { it.kind }
        assertTrue(
            kinds.indexOf(ManualJournalAccessKind.RECORD_REVISION) <
                kinds.indexOf(ManualJournalAccessKind.REPLACE_LINES),
            "the revision is recorded before the lines are replaced: $kinds",
        )
    }

    @Test
    fun `a refused amendment records no revision`() {
        val journal = seed(rowVersion = 4)

        assertFailsWith<ConflictException> {
            service.amend(
                AmendManualJournalCommand(actingAs(MAKER), journal.id, 3, content()),
            )
        }

        assertTrue(journals.revisions.isEmpty())
    }

    @Test
    fun `a draft with a blank title or narrative is refused and recorded DENIED`() {
        // #389: the refusal used to leave no row at all, so a refused draft was invisible.
        val blanks =
            listOf(
                content(title = " "),
                content().copy(narrative = ""),
                content(title = "\t").copy(narrative = "\n"),
            )
        blanks.forEach { blank ->
            val refused =
                assertFailsWith<InvalidOperationException> {
                    service.create(CreateManualJournalCommand(actingAs(MAKER), blank))
                }
            assertEquals(PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED, refused.code)
        }

        assertTrue(journals.journals.isEmpty(), "nothing is drafted")
        assertEquals(blanks.size, auditEvents.size, "one row per refused attempt")
        auditEvents.forEach { denied ->
            assertEquals(AuditOutcome.DENIED, denied.outcome)
            assertEquals(AccountingAuditActions.JOURNAL_CREATE_MANUAL, denied.action)
            assertEquals("MANUAL_JOURNAL", denied.resourceType)
            assertNull(denied.resourceId, "no draft exists yet to name")
            assertEquals(
                mapOf("refusalCode" to PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED),
                denied.metadata,
            )
            assertNull(denied.reason)
        }
    }

    @Test
    fun `a refused branch draft's DENIED row names the branch it was for`() {
        // ADR 0031: a row's branch is the branch the event is about. A refused draft for a branch
        // must be findable by that branch's audit search like the drafts that were accepted.
        val branch = UUID.fromString("44444444-4444-4444-4444-444444444444")

        val blank = content(title = " ", branchId = branch)

        assertFailsWith<InvalidOperationException> {
            service.create(CreateManualJournalCommand(actingAs(MAKER), blank))
        }

        assertEquals(branch.toString(), auditEvents.single().branchId)
    }

    @Test
    fun `an amendment to a blank title or narrative is refused, recorded and changes nothing`() {
        val journal = seed(rowVersion = 2)

        val refused =
            assertFailsWith<InvalidOperationException> {
                service.amend(
                    AmendManualJournalCommand(
                        context = actingAs(MAKER),
                        journalId = journal.id,
                        expectedRowVersion = 2,
                        content = content().copy(narrative = "   "),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED, refused.code)
        assertTrue(journals.draftUpdates.isEmpty())
        val denied = auditEvents.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(AccountingAuditActions.JOURNAL_AMEND_MANUAL, denied.action)
        assertEquals(journal.id.toString(), denied.resourceId)
        assertEquals(
            mapOf("refusalCode" to PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED),
            denied.metadata,
        )
    }

    @Test
    fun `only the maker may amend a draft`() {
        val journal = seed()

        val refused =
            assertFailsWith<ForbiddenOperationException> {
                service.amend(amendment(journal, CHECKER))
            }

        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_NOT_THE_MAKER, refused.code)
        assertEquals(balancedLines(), journals.lines.getValue(journal.id))
        assertTrue(journals.draftUpdates.isEmpty())
    }

    @Test
    fun `a journal that has left DRAFT is no longer editable`() {
        listOf(
            ManualJournalStatus.PENDING_APPROVAL,
            ManualJournalStatus.POSTED,
            ManualJournalStatus.CANCELLED,
        ).forEach { status ->
            val journal = seed(status = status)

            val refused =
                assertFailsWith<ConflictException> { service.amend(amendment(journal, MAKER)) }

            assertEquals(
                PostingErrorCodes.MANUAL_JOURNAL_NOT_EDITABLE,
                refused.code,
                "status $status",
            )
        }
        assertTrue(journals.draftUpdates.isEmpty())
    }

    @Test
    fun `amending a journal that does not exist, or is another tenant's, is not found`() {
        val absent =
            assertFailsWith<ResourceNotFoundException> {
                service.amend(
                    AmendManualJournalCommand(actingAs(MAKER), uuidV7(), 0, content()),
                )
            }
        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND, absent.code)

        val theirs = seed(organisationId = OTHER_ORGANISATION)
        val hidden =
            assertFailsWith<ResourceNotFoundException> {
                service.amend(amendment(theirs, MAKER))
            }

        // Tenant-scoped, and the permission was checked before the row was looked for either way.
        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND, hidden.code)
        assertEquals(
            listOf(
                AccountingPermissions.JOURNAL_CREATE_MANUAL,
                AccountingPermissions.JOURNAL_CREATE_MANUAL,
            ),
            permissions.checkedCodes,
        )
        assertTrue(journals.draftUpdates.isEmpty())
    }

    @Test
    fun `a store that refuses the header's compare-and-set answers with the same stale conflict`() {
        // Unreachable while the caller holds the row lock, which is why it is worth stating: a
        // future caller that does not hold it must get the answer a retrying client already knows.
        val journal = seed()
        val refusing = serviceOver(StoreRefusingDraftUpdate(journals))

        val stale =
            assertFailsWith<ConflictException> { refusing.amend(amendment(journal, MAKER)) }

        assertEquals(ManualJournalPolicy.staleEdit().code, stale.code)
        assertEquals(ManualJournalPolicy.staleEdit().message, stale.message)
        assertTrue(auditEvents.isEmpty())
    }

    // ---- get --------------------------------------------------------------------------------

    @Test
    fun `reading a journal gates on the permission, then the snapshot, then the rows`() {
        val journal = seed()
        permissions.refuse(AccountingPermissions.JOURNAL_VIEW)

        assertFailsWith<ForbiddenOperationException> {
            service.get(ORGANISATION, journal.id, CHECKER)
        }
        assertTrue(snapshotReads.isEmpty())
        assertTrue(journals.accesses.isEmpty())

        permissions.allow(AccountingPermissions.JOURNAL_VIEW)
        stableSnapshot = false
        val torn =
            assertFailsWith<ConflictException> { service.get(ORGANISATION, journal.id, CHECKER) }
        assertEquals(PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE, torn.code)
        assertEquals(1, snapshotReads.size)
        assertTrue(journals.accesses.isEmpty())

        stableSnapshot = true
        val detail = service.get(ORGANISATION, journal.id, CHECKER)

        assertEquals(journal, detail.journal)
        assertEquals(balancedLines(), detail.lines)
        assertEquals(3, permissions.checkedCodes.count { it == AccountingPermissions.JOURNAL_VIEW })
    }

    // ---- revisions --------------------------------------------------------------------------

    @Test
    fun `reading revisions gates on the permission and the page before any row is read`() {
        val journal = seed()
        permissions.refuse(AccountingPermissions.JOURNAL_VIEW)

        assertFailsWith<ForbiddenOperationException> {
            service.revisions(ListManualJournalRevisionsQuery(ORGANISATION, journal.id, CHECKER))
        }
        assertTrue(journals.accesses.isEmpty())

        permissions.allow(AccountingPermissions.JOURNAL_VIEW)
        val tooLarge = PaginationProperties().maxPageSize + 1
        listOf(-1 to null, 0 to 0, 0 to tooLarge).forEach { (page, size) ->
            val invalid =
                assertFailsWith<InvalidOperationException> {
                    service.revisions(
                        ListManualJournalRevisionsQuery(
                            ORGANISATION,
                            journal.id,
                            CHECKER,
                            page,
                            size,
                        ),
                    )
                }
            assertEquals(PostingErrorCodes.HISTORY_PAGE_INVALID, invalid.code)
        }
        assertTrue(journals.accesses.isEmpty())
        assertTrue(snapshotReads.isEmpty())
    }

    @Test
    fun `revisions are read in order, paged, and a missing journal is not found`() {
        val journal = seed(rowVersion = 0)
        listOf("First", "Second", "Third").forEachIndexed { version, title ->
            service.amend(
                AmendManualJournalCommand(
                    actingAs(MAKER),
                    journal.id,
                    version.toLong(),
                    content(title = title),
                ),
            )
        }

        val page =
            service.revisions(
                ListManualJournalRevisionsQuery(ORGANISATION, journal.id, CHECKER, 1, 2),
            )

        assertEquals(3, page.totalItems)
        assertEquals(listOf(3), page.items.map { it.revisionNumber })
        assertEquals("Second", page.items.single().title, "revision 3 is what the third replaced")
        assertEquals(1, snapshotReads.count { it.contains("revisions") })
        val missing =
            assertFailsWith<ResourceNotFoundException> {
                service.revisions(ListManualJournalRevisionsQuery(ORGANISATION, uuidV7(), CHECKER))
            }
        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND, missing.code)
    }

    @Test
    fun `reading a journal that does not exist, or is another tenant's, is not found`() {
        val theirs = seed(organisationId = OTHER_ORGANISATION)

        listOf(uuidV7(), theirs.id).forEach { journalId ->
            val missing =
                assertFailsWith<ResourceNotFoundException> {
                    service.get(ORGANISATION, journalId, CHECKER)
                }
            assertEquals(
                PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND,
                missing.code,
                "journal $journalId",
            )
        }
    }
}

/** Refuses [updateDraft] while the locked row's version matched: the port's own last word. */
private class StoreRefusingDraftUpdate(
    delegate: FakeManualJournalStore,
) : ManualJournalStore by delegate {
    override fun updateDraft(
        organisationId: UUID,
        journalId: UUID,
        content: ManualJournalDraftContent,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean = false
}

/**
 * Stands in for the proxy the container wraps [SerializablePostingTransaction] in.
 *
 * The real bean carries `@Transactional(isolation = SERIALIZABLE)`, and every effect that matters
 * to a unit test comes from the proxy rather than from the method body, which is a bare `work()`.
 * Constructed directly, as it must be here, the annotation is inert: no transaction opens, so the
 * posting engine's own `requireActiveTransaction` refuses the approval before any of the sequence
 * these suites exist to assert has run.
 *
 * Raising the flag here rather than in a `@BeforeEach` is what keeps the shape honest. Approval
 * owns its transaction now, and `PostingTransactionBoundary.execute` refuses to run inside one
 * that is already open; a fixture that raised the flag for the whole test would have to disarm
 * that refusal to keep working, and would then be asserting against a wiring the production code
 * rejects. Here the flag is false on the way into the boundary, exactly as it is in production,
 * and true only for the span the transaction would have covered.
 */
private class TransactionOpeningStandIn : SerializablePostingTransaction() {
    override fun <T : Any> run(work: () -> T): T {
        TransactionSynchronizationManager.setActualTransactionActive(true)
        return try {
            work()
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
    }
}

/**
 * The collaborators every manual-journal service test needs, and the builders that feed them.
 *
 * Shared by [ManualJournalServiceTests] and `ManualJournalApprovalServiceTests`, which split the
 * one service between them along the maker/checker seam. The posting engine is the real one,
 * assembled by [PostingEngineHarness] over its own in-memory ports rather than stubbed, because a
 * stub cannot fail the way a posting fails - and the approval path's whole interest is in what the
 * service does when it does.
 *
 * The engine requires an active transaction and approval now *owns* one:
 * `PostingTransactionBoundary.execute` refuses to run inside a transaction that is already open,
 * so the flag cannot simply be raised around every test any more. [TransactionOpeningStandIn]
 * stands in for the container proxy instead, raising the flag only for the span the boundary would
 * have held a transaction over. Nothing rolls back, so the assertions about a refused operation
 * are about what was *never attempted*, which is the stronger statement anyway.
 */
open class ManualJournalServiceTestFixture {
    private val clock = Clock.fixed(NOW, ZoneOffset.UTC)
    private val contextLookup =
        MutableContextLookup(AccountingContext(ORGANISATION, BRANCH, MAKER, CORRELATION))
    private val harness =
        PostingEngineHarness(ORGANISATION, PERIOD, TODAY, CURRENCY, clock, contextLookup)

    /** The chart of accounts the service validates lines against, recording its lookups. */
    internal val accounts = harness.accounts

    /** The tenant lookup; add a branch to `foreignBranches` to make it another tenant's. */
    internal val tenantLookup = harness.tenants

    /** The ledger write port, holding whatever an approval posted. */
    internal val postings = harness.postings

    /** The gapless journal counter; set `next` to null to make the engine refuse. */
    internal val numbers = harness.numbers

    /** The permission guard, recording every check in order. */
    internal val permissions = FakeAccountingPermissionGuard()

    /** The separation-of-duties lookup over the transition log. */
    internal val makers = FakeManualJournalMakerResolver()

    /** Every transition the executor logged, in order. */
    internal val transitionLogs = mutableListOf<TransitionLog>()

    private val transitions =
        TransitionExecutor(
            clock,
            TransitionLogRepository { transitionLogs += it },
            NoTransitionEvents(),
        )

    /** Every audit event the service raised, in order. */
    internal val auditEvents = mutableListOf<AuditEvent>()

    private val auditService = AuditService(AuditEventRepository { auditEvents += it }, clock)

    /** The name of every operation that asked for a stable snapshot, in order. */
    internal val snapshotReads = mutableListOf<String>()

    /** Set false to make the next snapshot check report a torn read. */
    internal var stableSnapshot = true

    private val snapshots =
        SnapshotIsolationGuard { _, operation ->
            snapshotReads += operation
            if (!stableSnapshot) {
                throw ConflictException(
                    code = PostingErrorCodes.SNAPSHOT_ISOLATION_UNAVAILABLE,
                    safeDetail = "The transaction does not hold one snapshot.",
                )
            }
        }

    /**
     * The transaction boundary approval enters, over a stand-in for the container's proxy.
     *
     * [SerializablePostingTransaction] is a plain object here, not a proxied bean, so its `run` is
     * an ordinary call that opens nothing - and the posting engine refuses a posting with no
     * transaction active. [TransactionOpeningStandIn] supplies the one thing the proxy would have:
     * the flag is raised for exactly the span the real transaction would have covered, and lowered
     * again whether the work returned or threw. Raising it for the whole test instead, as this
     * fixture used to, now trips the boundary's own `check` that nothing is already open - and
     * that check is worth leaving armed here, because it is the only thing standing between a
     * future caller and a posting that silently joins a `READ COMMITTED` transaction.
     */
    private val boundary = PostingTransactionBoundary(TransactionOpeningStandIn())

    /** The business day a submission reads (#582). */
    internal val businessDates = FakeBusinessDateLookup()

    /** The manual-journal store the service under test writes through. */
    internal val journals = FakeManualJournalStore()

    /** The service under test, over [journals]. */
    internal val service = serviceOver(journals)

    @BeforeEach
    fun seedChartOfAccounts() {
        accounts.put(DEBIT_ACCOUNT)
        accounts.put(CREDIT_ACCOUNT)
        accounts.put(RULE_FED_ACCOUNT, manualPostingAllowed = false)
        accounts.put(CONTROL_ACCOUNT, controlAccount = true)
    }

    @AfterEach
    fun clearTransaction() {
        // Belt and braces. The stand-in lowers the flag in a `finally`, but it lives in a
        // thread-local that JUnit reuses across classes, so a leak here would surface as an
        // unrelated suite's posting mysteriously succeeding.
        TransactionSynchronizationManager.setActualTransactionActive(false)
    }

    /** Builds the service over [store], for the suites that decorate one of its refusals. */
    internal fun serviceOver(store: ManualJournalStore) =
        ManualJournalService(
            journals = store,
            revisionStore = journals,
            accounts = accounts,
            accountNames = RecordingAccountNames(),
            tenants = harness.tenants,
            makers = makers,
            engine = harness.engine,
            permissions = permissions,
            transitions = transitions,
            auditService = auditService,
            snapshots = snapshots,
            boundary = boundary,
            controls = AccountingControls(permissions, contextLookup, auditService),
            pagination = PaginationProperties(),
            rateChecks = harness.rateChecks,
            businessDates = businessDates,
            authority =
                AuthorityLimitGuard(
                    NoAuthorityLimits,
                    AccountingControls(permissions, contextLookup, auditService),
                ),
        )

    /**
     * Acts as [actorId], installing them as the ambient context too.
     *
     * The engine reconciles the caller's context against the ambient one, so a command whose actor
     * is not the request's actor is a `CONTEXT_MISMATCH` rather than the refusal under test.
     */
    internal fun actingAs(
        actorId: UUID,
        organisationId: UUID = ORGANISATION,
        branchId: UUID? = BRANCH,
    ): AccountingContext {
        val context = AccountingContext(organisationId, branchId, actorId, CORRELATION)
        contextLookup.context = context
        return context
    }

    /** A transition command against [journal], acting as [actorId]. */
    internal fun move(
        journal: ManualJournal,
        actorId: UUID,
        reason: String? = null,
    ) = ManualJournalTransitionCommand(
        context = actingAs(actorId),
        journalId = journal.id,
        reason = reason,
    )

    /** An amendment of [journal] at its current row version, acting as [actorId]. */
    internal fun amendment(
        journal: ManualJournal,
        actorId: UUID,
    ) = AmendManualJournalCommand(
        context = actingAs(actorId),
        journalId = journal.id,
        expectedRowVersion = journal.rowVersion,
        content = content(title = "Restated"),
    )

    /** Draft content that passes validation unless a caller deliberately breaks it. */
    internal fun content(
        title: String = "Adjustment",
        externalReference: String? = "ADV-4471",
        branchId: UUID? = null,
        lines: List<ManualJournalLine> = balancedLines(),
    ) = ManualJournalDraftContent(
        title = title,
        externalReference = externalReference,
        narrative = NARRATIVE,
        branchId = branchId,
        transactionDate = null,
        valueDate = null,
        postingDate = null,
        lines = lines,
    )

    /** Two lines, one each side, balanced unless [credit] is given a different amount. */
    internal fun balancedLines(
        debit: String = "10.00",
        credit: String = debit,
        debitAccount: UUID = DEBIT_ACCOUNT,
    ) = listOf(
        line(1, debitAccount, PostingSide.DEBIT, debit),
        line(2, CREDIT_ACCOUNT, PostingSide.CREDIT, credit),
    )

    /** One draft line. */
    internal fun line(
        lineNumber: Int,
        accountId: UUID,
        side: PostingSide,
        amount: String,
    ) = ManualJournalLine(
        lineNumber = lineNumber,
        accountId = accountId,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = CURRENCY,
        narrative = null,
    )

    /** Stores a journal and its lines directly, as a maker would have left them. */
    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    internal fun seed(
        status: ManualJournalStatus = ManualJournalStatus.DRAFT,
        createdBy: UUID = MAKER,
        organisationId: UUID = ORGANISATION,
        rowVersion: Long = 0,
        lines: List<ManualJournalLine> = balancedLines(),
        branchId: UUID? = BRANCH,
    ): ManualJournal {
        val journal =
            ManualJournal(
                id = uuidV7(),
                organisationId = organisationId,
                branchId = branchId,
                title = "Adjustment",
                externalReference = "ADV-4471",
                narrative = NARRATIVE,
                status = status,
                statusReason = null,
                transactionDate = null,
                valueDate = null,
                postingDate = null,
                journalEntryId = null,
                createdBy = createdBy,
                rowVersion = rowVersion,
            )
        journals.put(journal)
        journals.putLines(journal.id, lines)
        return journal
    }

    internal companion object {
        val ORGANISATION: UUID = uuidV7()
        val OTHER_ORGANISATION: UUID = uuidV7()
        val BRANCH: UUID = uuidV7()
        val MAKER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
        val PERIOD: UUID = uuidV7()
        val DEBIT_ACCOUNT: UUID = uuidV7()
        val CREDIT_ACCOUNT: UUID = uuidV7()
        val RULE_FED_ACCOUNT: UUID = uuidV7()
        val CONTROL_ACCOUNT: UUID = uuidV7()
        val TODAY: LocalDate = LocalDate.of(2026, 8, 15)
        val NOW: Instant = Instant.parse("2026-08-15T10:00:00Z")
        const val CURRENCY = "KES"
        const val CORRELATION = "corr-1"
        const val NARRATIVE = "Correct a mis-posting"
    }
}

/** An authority port that configures no limit: a tenant with none (ADR 0060 D10). */
private object NoAuthorityLimits : AuthorityLimits {
    override fun check(query: AuthorityLimitQuery): AuthorityLimitOutcome =
        AuthorityLimitOutcome.NONE_CONFIGURED
}
