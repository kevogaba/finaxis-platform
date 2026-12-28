package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.AuthorityLimitGuard
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.DeclaredRateChecks
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.PostingEntryKind
import com.finaxis.platform.accounting.application.observability.RejectionReason
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalAggregate
import com.finaxis.platform.accounting.domain.ManualJournalLifecycle
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.ManualJournalTransition
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingDatePolicy
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.persistence.UuidLockOrder
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * Manual journals: the one legitimate way to name general-ledger accounts by hand, and no way
 * around the engine, the maker-checker control or the immutable journal.
 *
 * A draft is an accounting-owned aggregate with explicit debit and credit lines, a mandatory
 * reason and its own transition log. Nothing about it touches `posting_request`, `journal_entry`
 * or `journal_line` until approval - and approval **is** the posting: `APPROVE` runs the
 * [PostingEngine] with the draft's lines as legs, `entry_type = 'MANUAL'`, and the draft's id as
 * the durable source, so an approved manual journal is an ordinary immutable journal with the same
 * period lock, account eligibility, balance check, gapless number and verification read as any
 * product posting. The client never sets `POSTED` and never supplies the journal identity.
 *
 * The controls, in the platform's established shape: `journal.create_manual` (`HIGH`) to draft,
 * `journal.submit` to submit, `journal.approve` (`CRITICAL`) to approve or reject; the approver is
 * not the most recent submitter nor the maker, resolved from `manual_journal_transition_log` and
 * the draft under the header's row lock, and a journal with no recorded submission is refused
 * (#364); every line's account has opted into manual posting and is not a control account, which
 * [GlAccountPostingPolicy.requireManualPostingAllowed] enforces; and every draft creation and
 * approval is audited. Correction of a posted manual journal is issue #43's reversal - there is no
 * edit and no delete.
 *
 * **Currencies (ADR 0050 decision 8).** A line is in its account's currency, refused at create and
 * amend so the mistake surfaces on the draft. A line in the functional currency is stored with the
 * rate `1` and its amount as its functional amount. A line in another currency carries the maker's
 * rate and functional amount, which must agree with its amount (decision 4) whenever they are
 * given, and may be left out while it is a draft; submission requires them on every line, bounds
 * the line on the FX-rounding account (decision 6) and balances the journal on functional amounts
 * (decision 5). Approval hands all three declarations to the engine, which checks them again. The
 * checker's approval is the human check of the rate (decision 12).
 */
@Service
// LargeClass: the telemetry refusal in `validateLines` (ADR 0052) took the class past the budget;
// the rest of the class is the lifecycle, and splitting it would move the lock protocol apart.
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class ManualJournalService(
    private val journals: ManualJournalStore,
    private val revisionStore: ManualJournalRevisionStore,
    private val accounts: GlAccountStore,
    private val accountNames: GlAccountNameLookup,
    private val tenants: AccountingTenantLookup,
    private val makers: ManualJournalMakerResolver,
    private val engine: PostingEngine,
    private val permissions: AccountingPermissionGuard,
    private val transitions: TransitionExecutor,
    private val auditService: AuditService,
    private val snapshots: SnapshotIsolationGuard,
    private val boundary: PostingTransactionBoundary,
    private val controls: AccountingControls,
    private val pagination: PaginationProperties,
    private val rateChecks: DeclaredRateChecks,
    private val businessDates: AccountingBusinessDateLookup,
    private val authority: AuthorityLimitGuard,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /** Creates a draft with its lines. */
    @Transactional
    fun create(command: CreateManualJournalCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_CREATE_MANUAL,
        )
        requireNarrated(
            attempt(
                command.context,
                AccountingAuditActions.JOURNAL_CREATE_MANUAL,
                journalId = null,
                branchId = command.content.branchId ?: command.context.branchId,
            ),
            command.content,
        )
        val lines = validateContent(command.context.organisationId, command.content)
        val journal =
            journals.create(
                NewManualJournal(
                    organisationId = command.context.organisationId,
                    branchId = command.content.branchId ?: command.context.branchId,
                    title = command.content.title,
                    externalReference = command.content.externalReference,
                    narrative = command.content.narrative,
                    transactionDate = command.content.transactionDate,
                    valueDate = command.content.valueDate,
                    postingDate = command.content.postingDate,
                    actorId = command.context.actorId,
                ),
            )
        journals.replaceLines(
            command.context.organisationId,
            journal.id,
            lines,
            command.context.actorId,
        )
        audit(
            command.context.copy(branchId = journal.branchId),
            AccountingAuditActions.JOURNAL_CREATE_MANUAL,
            journal.id,
            AuditSeverity.HIGH,
            narrativeFacts(journal) + externalReferenceFacts(journal),
        )
        return journal
    }

    /**
     * Replaces a draft's header and lines. Refused once submitted, and refused from a stale view.
     *
     * The amendment carries the row version the maker read, and it is compared against the version
     * under the header's lock. An earlier revision compared the locked row's version against
     * itself, which is always equal: two makers editing from one earlier view merely serialised,
     * and the second silently overwrote the first's whole header and line set while
     * `MANUAL_JOURNAL_STALE` advertised a protection that could never fire.
     *
     * The comparison runs before [validateContent] and before any line is touched, so a refused
     * amendment leaves the draft and its `row_version` exactly as they were.
     *
     * The version being replaced, header and lines as read under the lock, is appended to
     * `manual_journal_revision` before anything is overwritten (#387), in this transaction, so an
     * amendment and the record of what it replaced commit together. [revisions] reads them back.
     */
    @Transactional
    fun amend(command: AmendManualJournalCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_CREATE_MANUAL,
        )
        val current = lock(command.context.organisationId, command.journalId)
        requireAmendable(current, command)
        val lines = validateContent(command.context.organisationId, command.content)
        revisionStore.recordRevision(
            current,
            journals.findLines(command.context.organisationId, current.id),
            command.context.actorId,
        )
        journals.replaceLines(
            command.context.organisationId,
            current.id,
            lines,
            command.context.actorId,
        )
        if (!journals.updateDraft(
                command.context.organisationId,
                current.id,
                command.content,
                command.expectedRowVersion,
                command.context.actorId,
            )
        ) {
            // Defence in depth rather than a reachable branch: the caller holds the header's row
            // lock and has already compared the version under it, so the predicate cannot fail
            // here. Kept so the port's compare-and-set stays honest for any future caller that
            // does not hold the lock, and raised through the same helper so the two refusals
            // cannot answer a retrying caller differently.
            throw ManualJournalPolicy.staleEdit()
        }
        val amended = requireNotNull(journals.find(command.context.organisationId, current.id))
        audit(
            command.context.copy(branchId = amended.branchId),
            AccountingAuditActions.JOURNAL_AMEND_MANUAL,
            amended.id,
            AuditSeverity.HIGH,
            narrativeFacts(amended) +
                externalReferenceFacts(amended) +
                mapOf(
                    AccountingAuditCommands.AMENDED_FROM_ROW_VERSION to command.expectedRowVersion,
                    AccountingAuditCommands.LINE_COUNT to command.content.lines.size,
                ),
        )
        return amended
    }

    /**
     * The checks an amendment passes under the header lock, in order: the maker, a `DRAFT`, the
     * version the caller read, and a title and narrative that say something (a refusal of the last
     * is recorded `DENIED` against the draft and its branch, #389).
     */
    private fun requireAmendable(
        current: ManualJournal,
        command: AmendManualJournalCommand,
    ) {
        requireMaker(current, command.context.actorId)
        if (current.status != ManualJournalStatus.DRAFT) {
            throw ConflictException(
                code = PostingErrorCodes.MANUAL_JOURNAL_NOT_EDITABLE,
                safeDetail =
                    "Only a DRAFT manual journal can be amended; this one is ${current.status}.",
            )
        }
        ManualJournalPolicy.requireCurrentVersion(current, command.expectedRowVersion)
        requireNarrated(
            attempt(
                command.context,
                AccountingAuditActions.JOURNAL_AMEND_MANUAL,
                current.id,
                current.branchId,
            ),
            command.content,
        )
    }

    /** Submits a draft for approval. The maker's act. */
    @Transactional
    fun submit(command: ManualJournalTransitionCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_SUBMIT,
        )
        controls.boundReason(
            attempt(command.context, AccountingAuditActions.JOURNAL_SUBMIT, command.journalId),
            command.reason,
        )
        return move(
            command,
            ManualJournalTransition.SUBMIT,
            underLock = { current ->
                requireMaker(current, command.context.actorId)
                requireOpenDay(command.context.organisationId)
                validateLines(
                    command.context.organisationId,
                    journals.findLines(command.context.organisationId, current.id),
                    LineCompleteness.COMPLETE,
                    checkRatesFor = current,
                )
            },
        )
    }

    /**
     * Approves a submitted manual journal, which posts it.
     *
     * Approval **is** a posting, so it runs in the transaction
     * [PostingTransactionBoundary] opens at `SERIALIZABLE` rather than in one of this class's own:
     * [PostingEngine] refuses anything weaker with `accounting.snapshot_isolation_unavailable`, and
     * a `@Transactional` here would have opened a `READ COMMITTED` transaction that the boundary
     * merely joined, dropping the declared level without a word. The work itself is unchanged and
     * lives in [approveInTransaction], which is called directly - not through the proxy - because
     * the transaction is already open and the body must not be separately advised. The class keeps
     * its `@Service` stereotype, so dropping the annotation from this one method does not close the
     * class to proxying for the others.
     *
     * Refuses the actor who submitted it. The produced journal's id is written onto the draft in
     * the same compare-and-set that moves it to `POSTED`, so the draft, the transition log, the
     * audit event and the ledger rows commit together or not at all - and a serialization failure
     * rolls back all four, which is what makes the whole approval safe to re-run.
     */
    fun approve(command: ManualJournalTransitionCommand): ManualJournalApproval =
        boundary.execute("Approving a manual journal") { approveInTransaction(command) }

    /**
     * The same approval, joining a `SERIALIZABLE` transaction its caller already opened through
     * [PostingTransactionBoundary] - the shape an `@IdempotentMutation(transaction = SERIALIZABLE)`
     * route needs, since its idempotency record must commit with the journal and the boundary
     * refuses to nest (#358). `MANDATORY`, as `PostingService.reverseInTransaction` is: a call with
     * no transaction open is a wiring defect, and the isolation of the one it joins is still
     * verified by the engine's snapshot guard, so a caller below `SERIALIZABLE` is refused rather
     * than downgraded. [approve] reaches it directly, not through the proxy.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun approveInTransaction(command: ManualJournalTransitionCommand): ManualJournalApproval {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_APPROVE,
        )
        val attempt =
            attempt(command.context, AccountingAuditActions.JOURNAL_APPROVE, command.journalId)
        controls.requireAccountableActor(attempt)
        controls.boundReason(attempt, command.reason)
        lateinit var receipt: PostingReceipt
        val posted =
            move(
                command,
                ManualJournalTransition.APPROVE,
                underLock = { current ->
                    requireDifferentActorFromTheMakers(attempt, current)
                    requireSessionOnTheJournalsBranch(current)
                    requireWithinApprovalLimit(attempt, current)
                    receipt = post(command.context, current)
                },
                journalEntryId = { receipt.journalEntryId },
            )
        audit(
            command.context.copy(branchId = posted.branchId),
            AccountingAuditActions.JOURNAL_APPROVE,
            posted.id,
            AuditSeverity.CRITICAL,
            AccountingAuditCommands.reasonLength(command.reason) +
                externalReferenceFacts(posted) +
                mapOf(
                    AccountingAuditCommands.JOURNAL_ENTRY_ID to receipt.journalEntryId.toString(),
                    AccountingAuditCommands.ENTRY_NUMBER to receipt.journalReference,
                ),
        )
        return ManualJournalApproval(posted, receipt)
    }

    /** Rejects a submitted manual journal back to `DRAFT`, with a mandatory reason. */
    @Transactional
    fun reject(command: ManualJournalTransitionCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_APPROVE,
        )
        controls.requireReason(
            attempt(command.context, AccountingAuditActions.JOURNAL_REJECT, command.journalId),
            command.reason,
            ManualJournalPolicy::reasonRequired,
        )
        val rejected = move(command, ManualJournalTransition.REJECT)
        audit(
            command.context.copy(branchId = rejected.branchId),
            AccountingAuditActions.JOURNAL_REJECT,
            rejected.id,
            AuditSeverity.CRITICAL,
            AccountingAuditCommands.reasonLength(command.reason),
        )
        return rejected
    }

    /** Cancels a draft. Terminal. */
    @Transactional
    fun cancel(command: ManualJournalTransitionCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_CREATE_MANUAL,
        )
        controls.boundReason(
            attempt(command.context, AccountingAuditActions.JOURNAL_CANCEL, command.journalId),
            command.reason,
        )
        return move(
            command,
            ManualJournalTransition.CANCEL,
            underLock = { current -> requireMaker(current, command.context.actorId) },
        )
    }

    /**
     * Cancels a `DRAFT` whose maker can no longer act (#390): an administrator's act.
     *
     * [cancel] is the maker's own and stays theirs alone; this is the recovery when the maker has
     * left, gated by [AccountingPermissions.ACCOUNTING_DRAFT_CANCEL] through the break-glass path,
     * refused to a system-actor sentinel and without a reason
     * ([AccountingControls.requireStrandedDraftCancellation]), each
     * refusal audited `DENIED`. A stranded `PENDING_APPROVAL` journal is first rejected back to
     * `DRAFT` by a checker. Records the transition-log row and a `HIGH` audit row holding the
     * reason's length only.
     */
    @Transactional
    fun cancelStranded(command: ManualJournalTransitionCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        controls.requireStrandedDraftCancellation(
            attempt(
                command.context,
                AccountingAuditActions.JOURNAL_CANCEL_STRANDED,
                command.journalId,
            ),
            command.reason,
        )
        val cancelled = move(command, ManualJournalTransition.CANCEL)
        audit(
            command.context.copy(branchId = cancelled.branchId),
            AccountingAuditActions.JOURNAL_CANCEL_STRANDED,
            cancelled.id,
            AuditSeverity.HIGH,
            AccountingAuditCommands.reasonLength(command.reason),
        )
        return cancelled
    }

    /**
     * Reads one manual journal with its lines, permission-gated and tenant-scoped.
     *
     * `REPEATABLE READ`, because the header and the lines are two statements and this is the
     * representation a checker reviews before approving. Under the repository's default
     * `READ COMMITTED` an amendment committing between them pairs an old header - old title, old
     * narrative, old row version - with a new line set, and a checker could approve amounts they
     * never saw beside a reason that no longer describes them. The tear is one-directional, since
     * the header is read first, which makes it quiet rather than harmless.
     *
     * [SnapshotIsolationGuard] asks the database what isolation is actually in force: Spring drops
     * a declared isolation level without a word when the method joins a transaction that is already
     * open, so the annotation on its own is a request and not a guarantee.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun get(
        organisationId: UUID,
        journalId: UUID,
        actorId: UUID,
    ): ManualJournalDetail {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.JOURNAL_VIEW,
        )
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a manual journal",
        )
        val journal = journals.find(organisationId, journalId) ?: throw notFound()
        val lines = journals.findLines(organisationId, journalId)
        val names = accountNames.find(organisationId, lines.map { it.accountId })
        return ManualJournalDetail(journal, lines, names, functionalCurrency(organisationId))
    }

    /**
     * One bounded page of the versions amendments replaced, oldest first (#387): what the draft
     * said before, which [get] cannot show because an amendment overwrites it.
     *
     * The permission and scope [get] reads the current version under (`journal.view`,
     * tenant-wide), and the same `REPEATABLE READ` snapshot, so the page and its total agree. A
     * draft that does not exist is a 404, not an empty page; one never amended is an empty page.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun revisions(query: ListManualJournalRevisionsQuery): HistoryPage<ManualJournalRevision> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.JOURNAL_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a manual journal's revisions",
        )
        journals.find(query.organisationId, query.journalId) ?: throw notFound()
        val revisions =
            revisionStore.findRevisions(
                query.organisationId,
                query.journalId,
                query.page.toLong() * size,
                size,
            )
        // One read for the page: its revisions mostly name the same accounts.
        val names =
            accountNames.find(
                query.organisationId,
                revisions.flatMap { it.lines }.map { it.accountId }.distinct(),
            )
        return HistoryPage(
            items = revisions.map { it.copy(accountNames = names) },
            page = query.page,
            pageSize = size,
            totalItems = revisionStore.countRevisions(query.organisationId, query.journalId),
        )
    }

    // ---- mechanics --------------------------------------------------------------------------

    private fun move(
        command: ManualJournalTransitionCommand,
        transition: ManualJournalTransition,
        underLock: (ManualJournal) -> Unit = {},
        journalEntryId: () -> UUID? = { null },
    ): ManualJournal {
        val current = lock(command.context.organisationId, command.journalId)
        val definition = requireLegal(current, transition)
        underLock(current)
        if (!journals.updateStatus(
                command.context.organisationId,
                current.id,
                current.status,
                definition.to,
                command.reason,
                journalEntryId(),
                command.context.actorId,
            )
        ) {
            throw ConflictException(
                code = PostingErrorCodes.MANUAL_JOURNAL_STALE,
                safeDetail = "The manual journal's status changed while it was being moved.",
            )
        }
        transitions.execute(
            TransitionExecution(
                aggregate = ManualJournalAggregate(current.id, current.status),
                graph = ManualJournalLifecycle.GRAPH,
                transition = transition,
                actor =
                    TransitionActor(
                        type = ACTOR_TYPE_USER,
                        id = command.context.actorId.toString(),
                    ),
                command =
                    TransitionCommand(
                        reason = command.reason,
                        metadata =
                            mapOf(ORGANISATION_ID to command.context.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        return requireNotNull(journals.find(command.context.organisationId, current.id))
    }

    /**
     * A journal that names a branch posts under it, and only a session selected on that branch
     * may approve it; a tenant-wide or other-branch session is refused. Like a reversal's
     * `REVERSAL_BRANCH_MISMATCH` it is a plain refusal, not a `DENIED` audit row.
     */
    private fun requireSessionOnTheJournalsBranch(journal: ManualJournal) {
        val branchId = journal.branchId ?: return
        if (controls.ambientBranchId() != branchId) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.MANUAL_JOURNAL_BRANCH_MISMATCH,
                safeDetail =
                    "A manual journal is approved from the branch it names; select that branch.",
            )
        }
    }

    /**
     * The approver's authority limit (ADR 0060 W5, #508, decision I): the act's amount is the
     * draft's debit side as declared, in the tenant's functional currency, judged at the draft's
     * branch before the engine runs. A tenant with no functional currency has nothing to judge: the
     * posting refuses it on its own terms.
     */
    private fun requireWithinApprovalLimit(
        attempt: ControlAttempt,
        journal: ManualJournal,
    ) {
        // Fails closed like `post` does: a tenant with no functional currency is a 409 here too.
        val functionalCurrency = functionalCurrency(attempt.organisationId)
        authority.requireWithinLimit(
            attempt.copy(branchId = journal.branchId),
            AuthorityOperationClass.JOURNAL_APPROVE,
            journal.branchId,
            debitFunctionalTotal(
                journals.findLines(attempt.organisationId, journal.id),
                functionalCurrency,
            ),
            functionalCurrency,
        )
    }

    /** The debit lines' functional amounts summed (see [functionalAmountOf]). */
    private fun debitFunctionalTotal(
        lines: List<ManualJournalLine>,
        functionalCurrency: String,
    ): BigDecimal =
        lines
            .filter { it.side == PostingSide.DEBIT }
            .fold(BigDecimal.ZERO) { total, line ->
                total + functionalAmountOf(line, functionalCurrency)
            }

    /**
     * A line's functional amount. Only a line already in the functional currency may stand for
     * itself; a foreign line without one is a stored-state defect, never judged at its foreign
     * amount (an approval reads only lines converted at submission).
     */
    private fun functionalAmountOf(
        line: ManualJournalLine,
        functionalCurrency: String,
    ): BigDecimal =
        line.functionalAmount ?: run {
            check(line.currencyCode == functionalCurrency) {
                "a foreign manual journal line carries no functional amount"
            }
            line.amount
        }

    /** The posting itself: the draft's lines become legs, and the engine does the rest. */
    private fun post(
        context: AccountingContext,
        journal: ManualJournal,
    ): PostingReceipt {
        val lines =
            validateLines(
                context.organisationId,
                journals.findLines(context.organisationId, journal.id),
                LineCompleteness.COMPLETE,
            )
        return engine.post(
            LedgerPostingRequest(
                context = context.copy(branchId = journal.branchId),
                source =
                    AccountingSourceReference(
                        sourceModule = SOURCE_MODULE,
                        sourceType = SOURCE_TYPE,
                        sourceId = journal.id,
                        idempotencyKey = "manual-journal:${journal.id}",
                    ),
                eventCode = EVENT_CODE,
                entryType = JournalEntryType.MANUAL,
                dates =
                    PostingDateRequest(
                        transactionDate = journal.transactionDate,
                        valueDate = journal.valueDate,
                        postingDate = journal.postingDate,
                    ),
                narrative = journal.narrative,
            ),
        ) {
            // Every line with its amount, rate and functional amount: the engine recomputes the
            // conversion of each (LegConversion.DECLARED), as submission did.
            ResolvedLegs(
                legs = lines.map(ManualJournalLineConversion::toLeg),
                postingRuleVersionId = null,
            )
        }
    }

    private fun lock(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal = journals.lockForStateChange(organisationId, journalId) ?: throw notFound()

    private fun requireLegal(
        current: ManualJournal,
        transition: ManualJournalTransition,
    ) = try {
        ManualJournalLifecycle.GRAPH.requireDefinition(current.status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED,
            safeDetail = "A ${current.status} manual journal cannot undergo ${transition.name}.",
            cause = ex,
        )
    }

    /**
     * A journal that waits for an approval stops the day from ending (#582, ADR 0067 M14), so it
     * is submitted only while the day is open, and the day is held until this commits. Taken after
     * the journal's own row, as an approval takes them.
     */
    private fun requireOpenDay(organisationId: UUID) {
        if (businessDates.currentBusinessDateForPosting(organisationId)?.postingAllowed == false) {
            throw ConflictException(
                code = PostingDatePolicy.BUSINESS_DATE_NOT_OPEN,
                safeDetail = "A journal is submitted while the business day is open.",
            )
        }
    }

    /**
     * Only the maker touches their own draft.
     *
     * `journal.create_manual` is a tenant-wide permission, so without this any holder of it could
     * amend another accountant's accounts and amounts, submit their draft - which would make the
     * real preparer eligible to approve it - or cancel it outright. The maker is
     * `manual_journal.created_by`, read under the row lock the caller already holds, which is the
     * same maker-from-the-record shape the fiscal-period, GL-account and posting-rule services use.
     */
    private fun requireMaker(
        journal: ManualJournal,
        actorId: UUID,
    ) {
        if (journal.createdBy != actorId) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.MANUAL_JOURNAL_NOT_THE_MAKER,
                safeDetail = "Only the maker of a manual journal may amend, submit or cancel it.",
            )
        }
    }

    /**
     * The checker is neither the latest submitter nor the journal's maker, and a journal whose log
     * records no submission is refused rather than opened to every checker (RUL-06, #364). Both
     * read under the header's row lock; a refusal is audited `DENIED`.
     */
    private fun requireDifferentActorFromTheMakers(
        attempt: ControlAttempt,
        current: ManualJournal,
    ) {
        val submitter =
            makers.lastActorFor(
                attempt.organisationId,
                current.id,
                ManualJournalTransition.SUBMIT,
            )
        controls.requireRecordedMakerOtherThan(attempt, submitter, ::selfApproval)
        controls.requireNotMaker(attempt, listOf(current.createdBy), ::selfApproval)
    }

    private fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.MANUAL_JOURNAL_SELF_APPROVAL,
            safeDetail =
                "A manual journal is approved by someone other than its maker and submitter, " +
                    "after a recorded submission.",
        )

    /** Validates a draft's content and returns its lines as they are to be stored. */
    private fun validateContent(
        organisationId: UUID,
        content: ManualJournalDraftContent,
    ): List<ManualJournalLine> {
        ManualJournalPolicy.requireStorableExternalReference(content.externalReference)
        // A branch of another tenant, or none, would otherwise surface as the foreign key's
        // violation (a 500 over REST); the refusal is named (#52).
        if (content.branchId != null &&
            !tenants.branchBelongsTo(organisationId, content.branchId)
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                safeDetail = "The branch does not belong to this organisation.",
            )
        }
        return validateLines(
            organisationId,
            content.lines,
            LineCompleteness.DRAFT,
            lockAccounts = true,
        )
    }

    /**
     * Every line names an existing account that has opted into manual posting, is not a control
     * account and holds the line's currency; lines are numbered without gaps and every conversion a
     * line declares agrees with its amount. Balance is the engine's to prove at posting, and is
     * also checked here on functional amounts so a maker learns of an unbalanced draft before a
     * checker sees it. Returns the lines converted: a line in the functional currency with the rate
     * `1` and its amount, a foreign line with its declarations at storage scale.
     *
     * [completeness] is [LineCompleteness.DRAFT] while the lines are being written: a foreign line
     * may still lack its conversion, and the balance is checked only once every line has a
     * functional amount. [LineCompleteness.COMPLETE] is submission and approval: every line must
     * be converted, the FX-rounding line is bounded, and the balance is checked (ADR 0050 decision
     * 8).
     *
     * [lockAccounts] is true when the lines are about to be **written to a draft** - creation and
     * amendment - and takes each account's shared lock, in ascending id order as the posting engine
     * does (#368). Deactivation asks, under the account's exclusive lock, whether a draft still
     * names it; a draft that read the account as postable without the lock could pass that question
     * a moment before it was asked, and commit a line against an account then withdrawn. With the
     * lock the draft either lands first, and the deactivation is refused, or waits for it and is
     * refused as naming an inactive account. Submission and approval only re-check lines already
     * stored, add no reference to an account, and so read without locking (approval's posting takes
     * the engine's own locks).
     *
     * [checkRatesFor] is the journal being **submitted**: its foreign lines' declared rates are
     * then checked against the approved reference on its posting date (or the current business
     * date while it has none), through the engine's own function (ADR 0054 decision 6). Approval
     * does not pass it: the engine re-checks the same lines inside its transaction, against the
     * references in force then, since one can be superseded between submission and approval.
     */
    private fun validateLines(
        organisationId: UUID,
        lines: List<ManualJournalLine>,
        completeness: LineCompleteness,
        lockAccounts: Boolean = false,
        checkRatesFor: ManualJournal? = null,
    ): List<ManualJournalLine> {
        ManualJournalPolicy.requireContiguous(lines)
        ManualJournalPolicy.requireSettledAmounts(lines)
        val accountsById =
            UuidLockOrder.sorted(lines.map { it.accountId }).associateWith { accountId ->
                val account =
                    (
                        if (lockAccounts) {
                            accounts.lockForPosting(organisationId, accountId)
                        } else {
                            accounts.findById(organisationId, accountId)
                        }
                    ) ?: throw InvalidOperationException(
                        code = PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
                        safeDetail = "A line names a general-ledger account that does not exist.",
                    )
                GlAccountPostingPolicy.requireManualPostingAllowed(account)
                // Retained earnings and the statutory reserve take no manual journal even when
                // the account allows manual posting (#524, ADR 0061 A7).
                GlAccountPostingPolicy.requireAdmitsEntryType(account, JournalEntryType.MANUAL)
                account
            }
        val functionalCurrency = functionalCurrency(organisationId)
        return try {
            ManualJournalLineConversion.convertLines(
                lines,
                accountsById,
                functionalCurrency,
                completeness,
                checkRatesFor?.let {
                    rateChecks.forLegs(
                        organisationId,
                        JournalEntryType.MANUAL,
                        lines.map(ManualJournalLineConversion::toLeg),
                        functionalCurrency,
                        it.postingDate,
                    )
                },
                // The flag's one tenant-level rule, read once for the lines that use it.
                hasRealisedAccount =
                    lines.none { it.settlesAtCarrying } ||
                        accounts.findDesignated(
                            organisationId,
                            GlAccountDesignation.FX_REALISED,
                        ) != null,
            )
        } catch (refusal: ApplicationException) {
            // The balance check runs here, before the engine is reached, so the engine never counts
            // it: this is the one place a draft, its amendment, its submission and its approval are
            // refused as unbalanced (ADR 0052). Only that reason is recorded; the exception is
            // rethrown as the same instance.
            if (RejectionReason.of(refusal.code) == RejectionReason.UNBALANCED) {
                telemetry.refused(PostingEntryKind.MANUAL, RejectionReason.UNBALANCED)
            }
            throw refusal
        }
    }

    private fun functionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /**
     * A draft carries a title and a narrative (its reason), and neither may be blank. Each is
     * checked through [AccountingControls.requireReason], so a refused draft or amendment is
     * recorded `DENIED` with the refusal code and no text (#389); the first blank field refuses.
     */
    private fun requireNarrated(
        attempt: ControlAttempt,
        content: ManualJournalDraftContent,
    ) {
        controls.requireText(attempt, content.title, ManualJournalPolicy::notNarrated)
        controls.requireText(attempt, content.narrative, ManualJournalPolicy::notNarrated)
    }

    /**
     * A controlled act on a manual journal, or on a draft not yet created ([journalId] null).
     * [branchId] is the branch the act is about (the draft's, or the one a new draft would take),
     * never the caller's selection (ADR 0031); null for a tenant-level draft or when not known.
     */
    private fun attempt(
        context: AccountingContext,
        action: String,
        journalId: UUID?,
        branchId: UUID? = null,
    ) = ControlAttempt(
        actorId = context.actorId,
        organisationId = context.organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = journalId,
        branchId = branchId,
    )

    /**
     * Records the event with identifiers, enumerations and lengths only (#366). The narrative, the
     * reason and the external reference are free text, and `audit_event` is append-only, kept for
     * seven years and read by every `audit.view` holder whatever their accounting permissions, so
     * it cannot hold them: they stay on the draft and its transition log, which `journal.view`
     * gates, and the row's resource id is the key to them.
     */
    private fun audit(
        context: AccountingContext,
        action: String,
        journalId: UUID,
        severity: AuditSeverity,
        facts: Map<String, Any?> = emptyMap(),
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = context.actorId,
                organisationId = context.organisationId,
                branchId = context.branchId,
                action = action,
                resourceType = RESOURCE_TYPE,
                resourceId = journalId,
                severity = severity,
                facts = facts,
            ),
        )
    }

    /**
     * The length of the draft's narrative: that one was written, never what it says.
     *
     * The text is on `manual_journal.narrative`, and on the posted journal's `narrative` after
     * approval, both gated by `journal.view`.
     */
    private fun narrativeFacts(journal: ManualJournal): Map<String, Any?> =
        AccountingAuditCommands.lengthOf(
            AccountingAuditCommands.NARRATIVE_LENGTH,
            journal.narrative,
        )

    /**
     * The length of the external reference, when the draft has one.
     *
     * The reference is on `manual_journal.external_reference` (`V12`). `journal_entry` has no such
     * column and `V7` is frozen, so the posted journal reaches it through the draft it came from
     * - and so does an investigator starting from the audit row, whose resource id is the draft.
     * The audit row itself does not copy it (#366): a document number is typed text.
     */
    private fun externalReferenceFacts(journal: ManualJournal): Map<String, Any?> =
        AccountingAuditCommands.lengthOf(
            AccountingAuditCommands.EXTERNAL_REFERENCE_LENGTH,
            journal.externalReference,
        )

    private fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND,
            safeDetail = "The manual journal does not exist.",
        )

    private companion object {
        const val ACTOR_TYPE_USER = "USER"
        const val RESOURCE_TYPE = "MANUAL_JOURNAL"
        const val ORGANISATION_ID = "organisationId"
        const val SOURCE_MODULE = AccountingSourceReference.ACCOUNTING_MODULE
        const val SOURCE_TYPE = MANUAL_JOURNAL_SOURCE_TYPE
        const val EVENT_CODE = "MANUAL_JOURNAL"
    }
}

/** Creates a draft manual journal. */
data class CreateManualJournalCommand(
    val context: AccountingContext,
    val content: ManualJournalDraftContent,
)

/**
 * Replaces a draft's content.
 *
 * [expectedRowVersion] is the `rowVersion` the caller read before editing, and it is required.
 * An optional one would leave the lost-update hole open for any caller that omitted it, and
 * `MANUAL_JOURNAL_STALE` would stay a promise rather than a guarantee. It sits before [content] so
 * a positional call written against the old shape fails to compile rather than binding silently.
 */
data class AmendManualJournalCommand(
    val context: AccountingContext,
    val journalId: UUID,
    val expectedRowVersion: Long,
    val content: ManualJournalDraftContent,
)

/** Moves a manual journal through its lifecycle. */
data class ManualJournalTransitionCommand(
    val context: AccountingContext,
    val journalId: UUID,
    val reason: String? = null,
)

/** A posted manual journal and the receipt of the journal it produced. */
data class ManualJournalApproval(
    val journal: ManualJournal,
    val receipt: PostingReceipt,
)

/** A request for one page of a draft's replaced versions. [pageSize] null takes the default. */
data class ListManualJournalRevisionsQuery(
    val organisationId: UUID,
    val journalId: UUID,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** A manual journal with its lines, and the currency its functional amounts are in. */
data class ManualJournalDetail(
    val journal: ManualJournal,
    val lines: List<ManualJournalLine>,
    val accountNames: Map<UUID, GlAccountName>,
    val functionalCurrencyCode: String,
)
