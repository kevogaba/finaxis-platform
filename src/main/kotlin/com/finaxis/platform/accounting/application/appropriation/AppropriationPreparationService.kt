package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AppropriationStatus
import com.finaxis.platform.accounting.domain.AppropriationTransition
import com.finaxis.platform.accounting.domain.SurplusAppropriation
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * The maker's half of a surplus appropriation (#524, ADR 0061 D11): create a draft, replace it,
 * submit it and withdraw it. Every act runs in order: reconcile, permission, accountable actor,
 * reasons, then the row lock. Only the maker changes a draft.
 */
@Service
@Suppress("LongParameterList")
class AppropriationPreparationService(
    private val appropriations: SurplusAppropriationStore,
    private val validator: AppropriationValidator,
    private val mover: AppropriationMover,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val auditService: AuditService,
    private val clock: Clock,
) {
    /** Creates a draft. For `LEDGER` the surplus is read and stored (R6). */
    @Transactional
    fun create(
        context: AccountingContext,
        input: AppropriationInput,
    ): SurplusAppropriation {
        val attempt = prepared(context, AccountingAuditActions.APPROPRIATION_CREATE, null)
        controls.boundReason(attempt, input.narrative, tooLong = ::narrativeTooLong)
        val judged = validator.judge(context.organisationId, input)
        val created =
            appropriations.create(
                NewAppropriation(
                    organisationId = context.organisationId,
                    yearEndDate = input.yearEndDate,
                    fiscalYearId = judged.fiscalYearId,
                    agmDate = input.agmDate,
                    postingDate = input.postingDate,
                    surplusSource = input.surplusSource,
                    netSurplus = judged.netSurplus,
                    functionalCurrencyCode = judged.functionalCurrencyCode,
                    narrative = normalised(input.narrative),
                    createdBy = context.actorId,
                    lines = judged.lines,
                ),
            )
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_CREATE,
                created,
                AuditSeverity.HIGH,
                narrativeFacts(created),
            ),
        )
        return created
    }

    /** Replaces the maker's own draft whole. Refused from a stale [expectedRowVersion]. */
    @Transactional
    fun amend(
        context: AccountingContext,
        appropriationId: UUID,
        input: AppropriationInput,
        expectedRowVersion: Long,
    ): SurplusAppropriation {
        val attempt =
            prepared(context, AccountingAuditActions.APPROPRIATION_AMEND, appropriationId)
        controls.boundReason(attempt, input.narrative, tooLong = ::narrativeTooLong)
        val draft = lockOwnDraft(attempt, context, appropriationId, expectedRowVersion)
        val judged = validator.judge(context.organisationId, input)
        mover.write(
            draft.copy(
                yearEndDate = input.yearEndDate,
                fiscalYearId = judged.fiscalYearId,
                agmDate = input.agmDate,
                postingDate = input.postingDate,
                surplusSource = input.surplusSource,
                netSurplus = judged.netSurplus,
                narrative = normalised(input.narrative),
            ),
            context.actorId,
        )
        appropriations.replaceLines(
            context.organisationId,
            appropriationId,
            judged.lines,
            context.actorId,
        )
        val amended = reread(context, appropriationId)
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_AMEND,
                amended,
                AuditSeverity.HIGH,
                narrativeFacts(amended),
            ),
        )
        return amended
    }

    /**
     * Submits the maker's draft: it is judged again, the surplus stored as it now stands (R6), and
     * every rule applied before it moves.
     */
    @Transactional
    fun submit(
        context: AccountingContext,
        appropriationId: UUID,
        expectedRowVersion: Long? = null,
    ): SurplusAppropriation {
        val attempt =
            prepared(context, AccountingAuditActions.APPROPRIATION_SUBMIT, appropriationId)
        val draft = lockOwnDraft(attempt, context, appropriationId, expectedRowVersion)
        val input = draft.toInput()
        val judged = validator.judge(context.organisationId, input)
        validator.requireRules(context.organisationId, input, judged)
        val now = Instant.now(clock)
        val submitted =
            mover.move(context, draft, AppropriationTransition.SUBMIT, null) {
                it.copy(
                    status = AppropriationStatus.PENDING_APPROVAL,
                    statusReason = null,
                    netSurplus = judged.netSurplus,
                    fiscalYearId = judged.fiscalYearId,
                    submittedBy = context.actorId,
                    submittedAt = now,
                )
            }
        auditService.record(
            appropriationAuditCommand(
                context,
                AccountingAuditActions.APPROPRIATION_SUBMIT,
                submitted,
                AuditSeverity.HIGH,
            ),
        )
        return submitted
    }

    /** Withdraws the maker's own draft, with an optional reason. */
    @Transactional
    fun cancel(
        context: AccountingContext,
        appropriationId: UUID,
        reason: String?,
    ): SurplusAppropriation {
        val attempt =
            prepared(context, AccountingAuditActions.APPROPRIATION_CANCEL, appropriationId)
        controls.boundReason(attempt, reason)
        val draft = lockOwnDraft(attempt, context, appropriationId, null)
        return cancelled(context, draft, reason, AccountingAuditActions.APPROPRIATION_CANCEL)
    }

    /**
     * Cancels a draft whose maker can no longer act: an administrator's act, through the
     * break-glass `accounting_draft.cancel`, with a mandatory reason. Not the maker's check. It
     * also needs `appropriation.view`, as a reversal does.
     */
    @Transactional
    fun cancelStranded(
        context: AccountingContext,
        appropriationId: UUID,
        reason: String,
    ): SurplusAppropriation {
        val action = AccountingAuditActions.APPROPRIATION_CANCEL_STRANDED
        controls.reconcile(context.actorId, context.organisationId)
        controls.requireStrandedDraftCancellation(
            appropriationAttempt(context, action, appropriationId),
            reason,
        )
        // The answer is the whole appropriation, which only its view may read.
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.APPROPRIATION_VIEW,
        )
        val draft =
            appropriations.lock(context.organisationId, appropriationId)
                ?: throw appropriationNotFound()
        requireUnchangedDraft(draft, expectedRowVersion = null)
        return cancelled(context, draft, reason, action)
    }

    private fun cancelled(
        context: AccountingContext,
        draft: SurplusAppropriation,
        reason: String?,
        action: String,
    ): SurplusAppropriation {
        val cancelled =
            mover.move(context, draft, AppropriationTransition.CANCEL, reason) {
                it.copy(
                    status = AppropriationStatus.CANCELLED,
                    statusReason = normalised(reason),
                )
            }
        auditService.record(
            appropriationAuditCommand(
                context,
                action,
                cancelled,
                AuditSeverity.HIGH,
                AccountingAuditCommands.reasonLength(reason),
            ),
        )
        return cancelled
    }

    private fun prepared(
        context: AccountingContext,
        action: String,
        appropriationId: UUID?,
    ): ControlAttempt {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.APPROPRIATION_PREPARE,
        )
        val attempt = appropriationAttempt(context, action, appropriationId)
        controls.requireAccountableActor(attempt)
        return attempt
    }

    /** The maker's own draft under its lock: not found, not the maker, not a draft, stale. */
    private fun lockOwnDraft(
        attempt: ControlAttempt,
        context: AccountingContext,
        appropriationId: UUID,
        expectedRowVersion: Long?,
    ): SurplusAppropriation {
        val draft =
            appropriations.lock(context.organisationId, appropriationId)
                ?: throw appropriationNotFound()
        if (draft.createdBy != context.actorId) {
            controls.refuse(
                attempt,
                ForbiddenOperationException(
                    code = PostingErrorCodes.APPROPRIATION_NOT_THE_MAKER,
                    safeDetail =
                        "Only the maker of an appropriation may change, submit or withdraw it.",
                ),
            )
        }
        requireUnchangedDraft(draft, expectedRowVersion)
        return draft
    }

    private fun requireUnchangedDraft(
        draft: SurplusAppropriation,
        expectedRowVersion: Long?,
    ) {
        if (draft.status != AppropriationStatus.DRAFT) {
            throw ConflictException(
                code = PostingErrorCodes.APPROPRIATION_TRANSITION_NOT_ALLOWED,
                safeDetail = "Only a draft appropriation can change.",
            )
        }
        draft.requireAsRead(expectedRowVersion)
    }

    private fun reread(
        context: AccountingContext,
        appropriationId: UUID,
    ): SurplusAppropriation =
        checkNotNull(appropriations.find(context.organisationId, appropriationId)) {
            "a locked appropriation is found"
        }

    private fun narrativeFacts(appropriation: SurplusAppropriation): Map<String, Any?> =
        appropriation.narrative
            ?.let { mapOf(AccountingAuditCommands.NARRATIVE_LENGTH to it.length) }
            .orEmpty()

    private fun narrativeTooLong() =
        AccountingControls.reasonTooLong(PostingErrorCodes.APPROPRIATION_NARRATIVE_TOO_LONG)

    private fun normalised(text: String?): String? = text?.trim()?.ifBlank { null }
}

/** The refusal of an appropriation the tenant does not have. */
internal fun appropriationNotFound() =
    ResourceNotFoundException(
        code = PostingErrorCodes.APPROPRIATION_NOT_FOUND,
        safeDetail = "The appropriation does not exist.",
    )
