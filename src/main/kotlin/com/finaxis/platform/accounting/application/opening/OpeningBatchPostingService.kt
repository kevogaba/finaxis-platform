package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.JournalMirror
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalLock
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.ledger.counterpartReversalsOf
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningBatchTransition
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What an approval produced: the batch as it now stands and the receipt of its journal. */
data class OpeningBatchPosting(
    val batch: OpeningBatch,
    val receipt: PostingReceipt,
)

/**
 * The checker's half of an opening-balance batch (#520, ADR 0061 D4, D5, B4): approval posts the
 * batch as `OPENING` journals through the engine, rejection returns it to draft, and reversal
 * mirrors the posted group, before trading only, through break-glass.
 *
 * The only caller of the engine with `OPENING`. Every method is `MANDATORY`: the route's
 * `SERIALIZABLE` boundary opens the transaction, so the engine's isolation guard sees it. The lock
 * order is the batch first, then the engine's own (organisation, branches, period, accounts,
 * counter), then the owners' of the detail (`OpeningSubledgerDetail`); nothing else locks the batch
 * but a change of that detail. The lines are read and judged again under the lock, so an
 * approval never posts what was judged at submission.
 */
@Service
@Suppress("LongParameterList")
class OpeningBatchPostingService(
    private val engine: PostingEngine,
    private val batches: OpeningBatchStore,
    private val lines: OpeningLineStore,
    private val accounts: GlAccountStore,
    private val journals: JournalReadStore,
    private val locks: JournalReversalLock,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val validator: OpeningBatchValidator,
    private val mover: OpeningBatchMover,
    private val details: OpeningDetailRegistry,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /**
     * Approves a pending batch and posts it. The checker may not be its maker or its submitter.
     * Refused unless every check of [OpeningBatchValidator] passes on the lines as they stand.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun approve(
        context: AccountingContext,
        batchId: UUID,
        reason: String?,
        expectedRowVersion: Long? = null,
    ): OpeningBatchPosting {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
        )
        val attempt = attempt(context, AccountingAuditActions.OPENING_BALANCE_APPROVE, batchId)
        controls.requireAccountableActor(attempt)
        controls.boundReason(attempt, reason)
        val batch = lockBatch(context, batchId)
        requireTransition(batch.status, OpeningBatchTransition.APPROVE)
        requireNotTheMaker(attempt, batch)
        batch.requireAsRead(expectedRowVersion)
        val lines = lines.linesOf(context.organisationId, batch.id)
        validator.requirePostable(batch, lines)
        val accountsById =
            accounts.findByIds(
                context.organisationId,
                lines.map { it.accountId }.toSet(),
            )
        val receipt =
            engine.post(approvalRequest(context, batch, lines)) {
                ResolvedLegs(legsOf(batch, lines, accountsById), postingRuleVersionId = null)
            }
        details.providers.forEach { it.posted(detailPosting(context, batch, receipt)) }
        val now = Instant.now(clock)
        val posted =
            mover.move(context, batch, OpeningBatchTransition.APPROVE, reason) {
                it.copy(
                    status = OpeningBatchStatus.POSTED,
                    statusReason = normalised(reason),
                    decidedBy = context.actorId,
                    decidedAt = now,
                    postingRequestId = receipt.postingRequestId,
                )
            }
        audit(
            context,
            AccountingAuditActions.OPENING_BALANCE_APPROVE,
            posted,
            AuditSeverity.CRITICAL,
            mapOf(
                AccountingAuditCommands.JOURNAL_ENTRY_ID to receipt.journalEntryId,
                AccountingAuditCommands.JOURNALS_POSTED to receipt.journals.size,
                AccountingAuditCommands.LINE_COUNT to lines.size,
            ) + AccountingAuditCommands.reasonLength(reason),
        )
        return OpeningBatchPosting(posted, receipt)
    }

    /**
     * Rejects a pending batch back to draft with a mandatory reason, for its maker to amend. The
     * checker may not be its maker or its submitter.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun reject(
        context: AccountingContext,
        batchId: UUID,
        reason: String,
        expectedRowVersion: Long? = null,
    ): OpeningBatch {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
        )
        val attempt = attempt(context, AccountingAuditActions.OPENING_BALANCE_REJECT, batchId)
        controls.requireAccountableActor(attempt)
        controls.requireReason(attempt, reason, failure = ::reasonRequired)
        val batch = lockBatch(context, batchId)
        requireTransition(batch.status, OpeningBatchTransition.REJECT)
        requireNotTheMaker(attempt, batch)
        batch.requireAsRead(expectedRowVersion)
        val now = Instant.now(clock)
        val rejected =
            mover.move(context, batch, OpeningBatchTransition.REJECT, reason) {
                it.copy(
                    status = OpeningBatchStatus.DRAFT,
                    statusReason = normalised(reason),
                    decidedBy = context.actorId,
                    decidedAt = now,
                )
            }
        audit(
            context,
            AccountingAuditActions.OPENING_BALANCE_REJECT,
            rejected,
            AuditSeverity.HIGH,
            AccountingAuditCommands.reasonLength(reason),
        )
        return rejected
    }

    /**
     * Reverses a posted batch, before trading only, as break-glass
     * ([AccountingPermissions.OPENING_BALANCE_REVERSE]
     * with a reason). The approver may not reverse it. Every journal of the batch's group is
     * mirrored in one reversal, dated the opening date, and the reversal is refused when any
     * journal other than an opening exists.
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun reverse(
        context: AccountingContext,
        batchId: UUID,
        reason: String,
    ): OpeningBatchPosting {
        controls.reconcile(context.actorId, context.organisationId)
        val attempt = attempt(context, AccountingAuditActions.OPENING_BALANCE_REVERSE, batchId)
        controls.requireBreakGlass(attempt, AccountingPermissions.OPENING_BALANCE_REVERSE)
        controls.requireAccountableActor(attempt)
        controls.requireReason(attempt, reason, failure = ::reversalReasonRequired)
        val batch = lockBatch(context, batchId)
        requireTransition(batch.status, OpeningBatchTransition.REVERSE)
        controls.requireNotMaker(attempt, listOf(batch.decidedBy), ::selfReversal)
        if (journals.existsOutsideOpenings(context.organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL,
                safeDetail = "The tenant has posted a journal that is not an opening.",
            )
        }
        val posting = reverseGroup(context, batch, reason)
        details.providers.asReversed().forEach {
            it.reversed(detailPosting(context, batch, posting))
        }
        val now = Instant.now(clock)
        val reversed =
            mover.move(context, batch, OpeningBatchTransition.REVERSE, reason) {
                it.copy(
                    status = OpeningBatchStatus.REVERSED,
                    reversedBy = context.actorId,
                    reversedAt = now,
                    reversalPostingRequestId = posting.postingRequestId,
                )
            }
        audit(
            context,
            AccountingAuditActions.OPENING_BALANCE_REVERSE,
            reversed,
            AuditSeverity.CRITICAL,
            mapOf(
                AccountingAuditCommands.REVERSAL_JOURNAL_ENTRY_ID to posting.journalEntryId,
                AccountingAuditCommands.JOURNALS_POSTED to posting.journals.size,
            ) + AccountingAuditCommands.reasonLength(reason),
        )
        return OpeningBatchPosting(reversed, posting)
    }

    /**
     * Posts the mirror of every journal the batch wrote, the primary's first, under the reversal's
     * lock and identity ([JournalReversalService.reversalSource]), with the engine's opening flag.
     */
    private fun reverseGroup(
        context: AccountingContext,
        batch: OpeningBatch,
        reason: String,
    ): PostingReceipt {
        val organisationId = context.organisationId
        val group =
            journals.findJournalEntriesForRequest(
                organisationId,
                checkNotNull(batch.postingRequestId) { "a posted batch has its posting" },
            )
        val primary = group.first()
        locks.lockForReversal(organisationId, primary.id)
        if (journals.findReversalIds(organisationId, group.map { it.id }).isNotEmpty()) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_BATCH_TRANSITION_NOT_ALLOWED,
                safeDetail = "The opening batch's journals are already reversed.",
            )
        }
        val byJournal = journals.findJournalLinesForEntries(organisationId, group.map { it.id })
        val legs =
            group.flatMap { journal ->
                val branch = if (journal.id == primary.id) null else journal.branchId
                JournalMirror.legs(byJournal[journal.id].orEmpty(), branch)
            }
        val request =
            LedgerPostingRequest(
                context = context.copy(branchId = primary.branchId),
                source = JournalReversalService.reversalSource(primary.id),
                eventCode = JournalReversalService.REVERSAL_EVENT,
                entryType = JournalEntryType.REVERSAL,
                dates = datesOn(batch.openingDate),
                narrative = reason,
                reversesJournalEntryId = primary.id,
                reversesOpening = true,
                counterpartReversals = counterpartReversalsOf(group),
            )
        return engine.post(request) { ResolvedLegs(legs, postingRuleVersionId = null) }
    }

    private fun detailPosting(
        context: AccountingContext,
        batch: OpeningBatch,
        receipt: PostingReceipt,
    ) = OpeningDetailPosting(
        organisationId = context.organisationId,
        batchId = batch.id,
        openingDate = batch.openingDate,
        actorId = context.actorId,
        journalByBranch = receipt.journals.associate { it.branchId to it.journalEntryId },
    )

    private fun approvalRequest(
        context: AccountingContext,
        batch: OpeningBatch,
        lines: List<OpeningLine>,
    ) = LedgerPostingRequest(
        context = AccountingContext(context.organisationId, null, context.actorId),
        source =
            AccountingSourceReference(
                AccountingSourceReference.ACCOUNTING_MODULE,
                SOURCE_TYPE,
                batch.id,
                "opening-balance:${batch.id}",
            ),
        eventCode = EVENT_CODE,
        entryType = JournalEntryType.OPENING,
        dates = datesOn(batch.openingDate),
        narrative = "Opening balances as of ${batch.openingDate}",
        counterpartBranchIds = lines.mapNotNullTo(mutableSetOf()) { it.branchId },
    )

    /**
     * The legs of the batch's lines. A line's branch is its leg's branch, head office has none, and
     * a control account's leg names the batch as its subledger reference (ADR 0061 D6).
     */
    private fun legsOf(
        batch: OpeningBatch,
        lines: List<OpeningLine>,
        accountsById: Map<UUID, GlAccount>,
    ): List<PostingLeg> =
        lines.map { line ->
            val control = accountsById[line.accountId]?.isControlAccount == true
            PostingLeg(
                accountId = line.accountId,
                side = line.side,
                amount = MonetaryAmount(line.amount, line.currencyCode),
                functionalPerUnitRate = line.functionalPerUnitRate,
                functionalAmount = line.functionalAmount,
                subledgerReference = if (control) batch.id.toString() else null,
                subledgerModule = if (control) SUBLEDGER_MODULE else null,
                branchId = line.branchId,
            )
        }

    private fun requireNotTheMaker(
        attempt: ControlAttempt,
        batch: OpeningBatch,
    ) {
        controls.requireNotMaker(
            attempt,
            listOf(batch.createdBy, batch.submittedBy),
            ::selfApproval,
        )
    }

    private fun lockBatch(
        context: AccountingContext,
        batchId: UUID,
    ): OpeningBatch =
        batches.lock(context.organisationId, batchId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.OPENING_BATCH_NOT_FOUND,
                safeDetail = "The opening batch does not exist.",
            )

    private fun datesOn(date: LocalDate) =
        PostingDateRequest(transactionDate = date, valueDate = date, postingDate = date)

    private fun attempt(
        context: AccountingContext,
        action: String,
        batchId: UUID,
    ) = ControlAttempt(
        actorId = context.actorId,
        organisationId = context.organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = batchId,
    )

    private fun audit(
        context: AccountingContext,
        action: String,
        batch: OpeningBatch,
        severity: AuditSeverity,
        facts: Map<String, Any?>,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = context.actorId,
                organisationId = context.organisationId,
                action = action,
                resourceType = RESOURCE_TYPE,
                resourceId = batch.id,
                severity = severity,
                facts =
                    mapOf(
                        AccountingAuditCommands.STATUS to batch.status.name,
                        AccountingAuditCommands.POSTING_DATE to batch.openingDate.toString(),
                    ) + facts,
            ),
        )
    }

    private fun normalised(text: String?): String? = text?.trim()?.ifBlank { null }

    private fun reasonRequired(): InvalidOperationException =
        InvalidOperationException(
            code = PostingErrorCodes.OPENING_REJECT_REASON_REQUIRED,
            safeDetail = "A reason is required to reject an opening batch.",
        )

    private fun reversalReasonRequired(): InvalidOperationException =
        InvalidOperationException(
            code = PostingErrorCodes.OPENING_REVERSAL_REASON_REQUIRED,
            safeDetail = "A reason is required to reverse an opening batch.",
        )

    private fun selfApproval(): ForbiddenOperationException =
        ForbiddenOperationException(
            code = PostingErrorCodes.OPENING_BATCH_SELF_APPROVAL,
            safeDetail = "The maker of an opening batch may not approve or reject it.",
        )

    private fun selfReversal(): ForbiddenOperationException =
        ForbiddenOperationException(
            code = PostingErrorCodes.OPENING_BATCH_SELF_REVERSAL,
            safeDetail = "The approver of an opening batch may not reverse it.",
        )

    private companion object {
        const val RESOURCE_TYPE = "OPENING_BALANCE_BATCH"
        const val SOURCE_TYPE = "OPENING_BALANCE_BATCH"
        const val EVENT_CODE = "OPENING_BALANCE"
        const val SUBLEDGER_MODULE = "accounting"
    }
}
