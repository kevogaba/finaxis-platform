package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedFund
import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareApprovalAct
import com.finaxis.platform.shares.application.ShareApprovalControls
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.requireShareReason
import com.finaxis.platform.shares.domain.DividendApproved
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Takes a computed dividend to its approval (#562, ADR 0064 S6, S19). The makers attach the
 * statement of the society's capital, submit, and may withdraw; a checker returns it with a reason
 * or approves it, which has it posted in the background. While the tenant has switched the second
 * person off, a maker may approve too, which the row and its audit then say.
 *
 * Locks: the appropriation, the declaration, then the organisation for the switch.
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of five acts; each is used directly.
class DividendApprovalService(
    private val guard: SharePermissionGuard,
    private val appropriated: AppropriatedFunds,
    private val declarations: DividendDeclarationStore,
    private val approvals: DividendApprovalStore,
    private val gates: DividendGates,
    private val documents: DocumentStore,
    private val controls: ShareApprovalControls,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /**
     * Attaches [content] as the statement of the society's capital of a draft, in place of an
     * earlier one, which is destroyed.
     */
    fun attachEvidence(
        actor: ShareActor,
        declarationId: UUID,
        content: ByteArray,
        contentType: String,
    ): DividendDeclaration {
        requirePermission(actor, SharePermissions.DIVIDEND_PREPARE)
        requireDraft(found(actor, declarationId, forUpdate = false))
        // The document store asks to be called before any row lock.
        val stored = documents.store(actor.organisationId, content, contentType, actor.actorId)
        val draft = requireDraft(found(actor, declarationId, forUpdate = true))
        val after = approvals.attachEvidence(draft, stored, actor.actorId)
        draft.decision.capitalEvidenceDocumentId?.let {
            documents.requestPurge(actor.organisationId, it, actor.actorId)
        }
        audit(ShareAuditActions.DIVIDEND_ATTACH_EVIDENCE, actor, after)
        return after
    }

    /** Submits the draft [declarationId], with the regulator's [approvalReference] if any. */
    fun submit(
        actor: ShareActor,
        declarationId: UUID,
        approvalReference: String?,
    ): DividendDeclaration {
        requirePermission(actor, SharePermissions.DIVIDEND_PREPARE)
        val (draft, source) = locked(actor, declarationId, ::requireDraft)
        gates.require(draft, source, approvalReference)
        val after = approvals.submit(draft, approvalReference, actor.actorId)
        audit(ShareAuditActions.DIVIDEND_SUBMIT, actor, after)
        return after
    }

    /** Takes back what the caller submitted, as a draft. */
    fun withdraw(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration {
        requirePermission(actor, SharePermissions.DIVIDEND_PREPARE)
        val pending = requirePending(found(actor, declarationId, forUpdate = true))
        if (pending.decision.submittedBy != actor.actorId) {
            deny(
                ShareAuditActions.DIVIDEND_WITHDRAW,
                actor,
                pending,
                DividendErrors.NOT_SUBMITTER,
                "Only the person who submitted this dividend may withdraw it.",
            )
        }
        val after = approvals.sendBack(pending, null, actor.actorId)
        audit(ShareAuditActions.DIVIDEND_WITHDRAW, actor, after)
        return after
    }

    /** Returns a pending dividend to its makers for [reason]; never by one of them. */
    fun sendBack(
        actor: ShareActor,
        declarationId: UUID,
        reason: String?,
    ): DividendDeclaration {
        requirePermission(actor, SharePermissions.DIVIDEND_APPROVE)
        val stated = requireShareReason(reason)
        val pending = requirePending(found(actor, declarationId, forUpdate = true))
        if (pending.madeBy(actor.actorId)) {
            denySelfDecision(ShareAuditActions.DIVIDEND_RETURN, actor, pending)
        }
        val after = approvals.sendBack(pending, stated, actor.actorId)
        audit(ShareAuditActions.DIVIDEND_RETURN, actor, after)
        return after
    }

    /** Approves a pending dividend, once every gate holds again, and has it posted. */
    fun approve(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration {
        requirePermission(actor, SharePermissions.DIVIDEND_APPROVE)
        val (pending, source) = locked(actor, declarationId, ::requirePending)
        val self = pending.madeBy(actor.actorId)
        if (self &&
            controls.requiresSecondPerson(actor.organisationId, ShareApprovalAct.DIVIDEND)
        ) {
            denySelfDecision(ShareAuditActions.DIVIDEND_APPROVE, actor, pending)
        }
        val terms = gates.require(pending, source, pending.decision.regulatorApprovalReference)
        val after = approvals.approve(pending, DividendApproval(terms, self), actor.actorId)
        events.publish(DividendApproved(after.organisationId, after.id))
        audit(ShareAuditActions.DIVIDEND_APPROVE, actor, after)
        return after
    }

    /** Reads the declaration for its appropriation, locks that, then locks the declaration. */
    private fun locked(
        actor: ShareActor,
        declarationId: UUID,
        requireState: (DividendDeclaration) -> DividendDeclaration,
    ): Pair<DividendDeclaration, AppropriatedFund> {
        val seen = requireState(found(actor, declarationId, forUpdate = false))
        // A declaration that is not ended keeps its appropriation from being reversed.
        val source =
            checkNotNull(
                appropriated.lock(
                    actor.organisationId,
                    seen.appropriationId,
                    AppropriationPurpose.DIVIDEND,
                ),
            )
        return requireState(found(actor, declarationId, forUpdate = true)) to source
    }

    private fun found(
        actor: ShareActor,
        declarationId: UUID,
        forUpdate: Boolean,
    ): DividendDeclaration =
        declarations.find(actor.organisationId, declarationId, forUpdate)
            ?: throw ResourceNotFoundException()

    private fun requireDraft(declaration: DividendDeclaration): DividendDeclaration {
        if (declaration.status != DividendDeclarationStatus.DRAFT) {
            conflict(DividendErrors.NOT_DRAFT, "The dividend is no longer a draft.")
        }
        return declaration
    }

    private fun requirePending(declaration: DividendDeclaration): DividendDeclaration {
        if (declaration.status != DividendDeclarationStatus.PENDING_APPROVAL) {
            conflict(DividendErrors.NOT_PENDING, "The dividend is not waiting for a decision.")
        }
        return declaration
    }

    private fun requirePermission(
        actor: ShareActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private fun audit(
        action: String,
        actor: ShareActor,
        declaration: DividendDeclaration,
    ) = auditService.record(ShareAuditCommands.dividend(action, actor.actorId, declaration))

    private fun denySelfDecision(
        action: String,
        actor: ShareActor,
        declaration: DividendDeclaration,
    ): Nothing =
        deny(
            action,
            actor,
            declaration,
            DividendErrors.SELF_DECISION,
            "A person who declared or submitted this dividend may not decide it.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    private fun deny(
        action: String,
        actor: ShareActor,
        declaration: DividendDeclaration,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            ShareAuditCommands.dividend(action, actor.actorId, declaration, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }
}
