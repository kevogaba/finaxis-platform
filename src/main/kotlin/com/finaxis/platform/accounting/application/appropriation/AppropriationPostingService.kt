package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AppropriationDependants
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.AuthorityLimitGuard
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.JournalMirror
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.JournalReversalLock
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.LedgerPostingRequest
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.AppropriationTransition
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.authority.AuthorityOperationClass
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** An act that posted: the appropriation as it now stands and the receipt of its journal. */
data class AppropriationPosting(
    val appropriation: SurplusAppropriation,
    val receipt: PostingReceipt,
)

/**
 * The checker's half of a surplus appropriation (#524, ADR 0061 D11): approval posts one
 * head-office `APPROPRIATION` journal, rejection returns it to draft, and reversal mirrors it.
 *
 * The only caller of the engine with `APPROPRIATION`. Every method is `MANDATORY`: the route's
 * `SERIALIZABLE` boundary opens the transaction. Approval takes the year-end period `FOR SHARE`
 * and then the row, so a reopen of the year cannot slip past it.
 */
@Service
@Suppress("LongParameterList")
class AppropriationPostingService(
    private val engine: PostingEngine,
    private val appropriations: SurplusAppropriationStore,
    private val validator: AppropriationValidator,
    private val mover: AppropriationMover,
    private val accounts: GlAccountStore,
    private val journals: JournalReadStore,
    private val periods: FiscalPeriodStateStore,
    private val locks: JournalReversalLock,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val limits: AuthorityLimitGuard,
    private val dependants: List<AppropriationDependants>,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /**
     * Approves a pending appropriation and posts it. The checker is neither maker nor submitter,
     * the rules are applied again, the surplus must be what was submitted (R6) and the total is
     * within the checker's limit (R5).
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun approve(
        context: AccountingContext,
        appropriationId: UUID,
        reason: String?,
        expectedRowVersion: Long? = null,
    ): AppropriationPosting {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.APPROPRIATION_APPROVE,
        )
        val attempt =
            accountable(context, AccountingAuditActions.APPROPRIATION_APPROVE, appropriationId)
        controls.boundReason(attempt, reason)
        val pending = lockForApproval(context, appropriationId)
        requireTransition(pending.status, AppropriationTransition.APPROVE)
        requireNotTheMaker(attempt, pending)
        pending.requireAsRead(expectedRowVersion)
        val input = pending.toInput()
        val judged = validator.judge(context.organisationId, input)
        if (judged.netSurplus.compareTo(pending.netSurplus) != 0) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_SURPLUS_CHANGED,
                safeDetail = "The year's surplus changed since submission; submit it again.",
            )
        }
        val minimum = validator.requireRules(context.organisationId, input, judged)
        limits.requireWithinLimit(
            attempt,
            AuthorityOperationClass.JOURNAL_APPROVE,
            null,
            pending.lines.sumOf { it.amount },
            pending.functionalCurrencyCode,
        )
        val request = approvalRequest(context, pending)
        val legs = legsOf(pending)
        val receipt =
            engine.post(request) { ResolvedLegs(legs, postingRuleVersionId = null) }
        val now = Instant.now(clock)
        val posted =
            mover.move(context, pending, AppropriationTransition.APPROVE, reason) {
                it.copy(
                    status = AppropriationStatus.POSTED,
                    statusReason = normalised(reason),
                    decidedBy = context.actorId,
                    decidedAt = now,
                    postingRequestId = receipt.postingRequestId,
                    minimumPercent = minimum.percent,
                    packVersionId = minimum.packVersionId,
                )
            }
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_APPROVE,
                posted,
                AuditSeverity.CRITICAL,
                mapOf(AccountingAuditCommands.JOURNAL_ENTRY_ID to receipt.journalEntryId) +
                    AccountingAuditCommands.reasonLength(reason),
            ),
        )
        return AppropriationPosting(posted, receipt)
    }

    /** Rejects a pending appropriation back to draft, with a mandatory reason. */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun reject(
        context: AccountingContext,
        appropriationId: UUID,
        reason: String,
        expectedRowVersion: Long? = null,
    ): SurplusAppropriation {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.APPROPRIATION_APPROVE,
        )
        val attempt =
            accountable(context, AccountingAuditActions.APPROPRIATION_REJECT, appropriationId)
        controls.requireReason(attempt, reason, failure = ::rejectReasonRequired)
        val pending = lock(context, appropriationId)
        requireTransition(pending.status, AppropriationTransition.REJECT)
        requireNotTheMaker(attempt, pending)
        pending.requireAsRead(expectedRowVersion)
        val now = Instant.now(clock)
        val rejected =
            mover.move(context, pending, AppropriationTransition.REJECT, reason) {
                it.copy(
                    status = AppropriationStatus.DRAFT,
                    statusReason = normalised(reason),
                    decidedBy = context.actorId,
                    decidedAt = now,
                )
            }
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_REJECT,
                rejected,
                AuditSeverity.HIGH,
                AccountingAuditCommands.reasonLength(reason),
            ),
        )
        return rejected
    }

    /**
     * Reverses a posted appropriation under `journal.reverse` and `appropriation.view`, with a
     * reason, by a person who neither made, submitted nor approved it (R10), dated [postingDate]
     * or the business date and never before the journal it reverses. Refused while a dividend
     * rests on it (#559).
     */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = [Throwable::class])
    fun reverse(
        context: AccountingContext,
        appropriationId: UUID,
        reason: String,
        postingDate: LocalDate?,
    ): AppropriationPosting {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.JOURNAL_REVERSE,
        )
        // The answer is the whole appropriation, which only its view may read.
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.APPROPRIATION_VIEW,
        )
        val attempt =
            accountable(context, AccountingAuditActions.APPROPRIATION_REVERSE, appropriationId)
        controls.requireReason(attempt, reason, failure = ::reversalReasonRequired)
        val posted = lock(context, appropriationId)
        requireTransition(posted.status, AppropriationTransition.REVERSE)
        controls.requireNotMaker(
            attempt,
            listOf(posted.createdBy, posted.submittedBy, posted.decidedBy),
            ::selfReversal,
        )
        if (dependants.any { it.restOn(context.organisationId, posted.id) }) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_HAS_DIVIDEND,
                safeDetail =
                    "A dividend or a declaration of deposit interest rests on this " +
                        "appropriation; withdraw or reverse it first.",
            )
        }
        val receipt = postReversal(context, attempt, posted, reason, postingDate)
        val now = Instant.now(clock)
        val reversed =
            mover.move(context, posted, AppropriationTransition.REVERSE, reason) {
                it.copy(
                    status = AppropriationStatus.REVERSED,
                    statusReason = normalised(reason),
                    reversedBy = context.actorId,
                    reversedAt = now,
                    reversalPostingRequestId = receipt.postingRequestId,
                )
            }
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_REVERSE,
                reversed,
                AuditSeverity.CRITICAL,
                mapOf(
                    AccountingAuditCommands.REVERSAL_JOURNAL_ENTRY_ID to receipt.journalEntryId,
                ) + AccountingAuditCommands.reasonLength(reason),
            ),
        )
        return AppropriationPosting(reversed, receipt)
    }

    private fun postReversal(
        context: AccountingContext,
        attempt: ControlAttempt,
        posted: SurplusAppropriation,
        reason: String,
        postingDate: LocalDate?,
    ): PostingReceipt {
        val organisationId = context.organisationId
        val original =
            checkNotNull(
                journals.findJournalEntryForRequest(
                    organisationId,
                    checkNotNull(posted.postingRequestId) { "a posted one has its posting" },
                ),
            ) { "a posting request of an appropriation has its journal" }
        locks.lockForReversal(organisationId, original.id)
        if (postingDate != null && postingDate.isBefore(original.postingDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL,
                safeDetail = "A reversal cannot be dated before the journal it reverses.",
            )
        }
        limits.requireWithinLimit(
            attempt,
            AuthorityOperationClass.JOURNAL_REVERSE,
            null,
            posted.lines.sumOf { it.amount },
            posted.functionalCurrencyCode,
        )
        val request =
            LedgerPostingRequest(
                context = context.copy(branchId = original.branchId),
                source = JournalReversalService.reversalSource(original.id),
                eventCode = JournalReversalService.REVERSAL_EVENT,
                entryType = JournalEntryType.REVERSAL,
                dates = PostingDateRequest(postingDate = postingDate),
                narrative = reason,
                reversesJournalEntryId = original.id,
            )
        val legs =
            JournalMirror.legs(journals.findJournalLines(organisationId, original.id), null)
        return engine.post(request) { ResolvedLegs(legs, postingRuleVersionId = null) }
    }

    private fun approvalRequest(
        context: AccountingContext,
        appropriation: SurplusAppropriation,
    ) = LedgerPostingRequest(
        context = AccountingContext(context.organisationId, null, context.actorId),
        source =
            AccountingSourceReference(
                AccountingSourceReference.ACCOUNTING_MODULE,
                SOURCE_TYPE,
                appropriation.id,
                "surplus-appropriation:${appropriation.id}",
            ),
        eventCode = EVENT_CODE,
        entryType = JournalEntryType.APPROPRIATION,
        dates =
            PostingDateRequest(
                transactionDate = appropriation.postingDate,
                valueDate = appropriation.postingDate,
                postingDate = appropriation.postingDate,
            ),
        narrative =
            appropriation.narrative
                ?: "Surplus appropriation for the year ended ${appropriation.yearEndDate}",
    )

    /** Retained earnings debited with the total, each line's account credited. */
    private fun legsOf(appropriation: SurplusAppropriation): List<PostingLeg> {
        val retained =
            checkNotNull(
                accounts.findDesignated(
                    appropriation.organisationId,
                    GlAccountDesignation.RETAINED_EARNINGS,
                ),
            ) { "the rules require a retained-earnings account" }
        val currency = appropriation.functionalCurrencyCode
        val debit =
            PostingLeg(
                retained.id,
                PostingSide.DEBIT,
                MonetaryAmount(appropriation.lines.sumOf { it.amount }, currency),
            )
        return listOf(debit) +
            appropriation.lines.map {
                PostingLeg(it.accountId, PostingSide.CREDIT, MonetaryAmount(it.amount, currency))
            }
    }

    /** The act's attempt, refused unless a person makes it. */
    private fun accountable(
        context: AccountingContext,
        action: String,
        appropriationId: UUID,
    ): ControlAttempt {
        val attempt = appropriationAttempt(context, action, appropriationId)
        controls.requireAccountableActor(attempt)
        return attempt
    }

    /**
     * The year-end period `FOR SHARE`, then the row. The first read is only for the year end; a
     * `DECLARED` year may have no period. At `SERIALIZABLE` a row changed since it fails the lock
     * and the route retries.
     */
    private fun lockForApproval(
        context: AccountingContext,
        appropriationId: UUID,
    ): SurplusAppropriation {
        val unlocked =
            appropriations.find(context.organisationId, appropriationId)
                ?: throw appropriationNotFound()
        periods.lockCoveringForPosting(context.organisationId, unlocked.yearEndDate)
        return lock(context, appropriationId)
    }

    private fun lock(
        context: AccountingContext,
        appropriationId: UUID,
    ): SurplusAppropriation =
        appropriations.lock(context.organisationId, appropriationId)
            ?: throw appropriationNotFound()

    private fun requireNotTheMaker(
        attempt: ControlAttempt,
        appropriation: SurplusAppropriation,
    ) {
        controls.requireNotMaker(
            attempt,
            listOf(appropriation.createdBy, appropriation.submittedBy),
        ) {
            ForbiddenOperationException(
                code = PostingErrorCodes.APPROPRIATION_SELF_APPROVAL,
                safeDetail = "The maker of an appropriation may not approve or reject it.",
            )
        }
    }

    private fun selfReversal() =
        ForbiddenOperationException(
            code = PostingErrorCodes.APPROPRIATION_SELF_REVERSAL,
            safeDetail = "The maker or approver of an appropriation may not reverse it.",
        )

    private fun rejectReasonRequired() =
        InvalidOperationException(
            code = PostingErrorCodes.APPROPRIATION_REJECT_REASON_REQUIRED,
            safeDetail = "A reason is required to reject an appropriation.",
        )

    private fun reversalReasonRequired() =
        InvalidOperationException(
            code = PostingErrorCodes.APPROPRIATION_REVERSAL_REASON_REQUIRED,
            safeDetail = "A reason is required to reverse an appropriation.",
        )

    private fun normalised(text: String?): String? = text?.trim()?.ifBlank { null }

    private companion object {
        const val SOURCE_TYPE = "SURPLUS_APPROPRIATION"
        const val EVENT_CODE = "SURPLUS_APPROPRIATION"
    }
}
