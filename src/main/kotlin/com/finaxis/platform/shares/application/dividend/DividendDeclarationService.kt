package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.accounting.AppropriatedFunds
import com.finaxis.platform.accounting.AppropriationPurpose.DIVIDEND
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.shares.SharePermissionGuard
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.DividendComputationRequested
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.SharePermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Prepares a dividend (#559, ADR 0064 S6, S21): declares it out of a posted appropriation, sets
 * the rates the general meeting resolved and has every account's share worked out in the
 * background. All of it is a draft, which its preparers change, compute again or cancel at will;
 * submission and approval follow in #562.
 *
 * Every act needs `dividend.prepare` tenant-wide. Locks: the appropriation, then the declaration.
 */
@Service
@Transactional
class DividendDeclarationService(
    private val guard: SharePermissionGuard,
    private val appropriated: AppropriatedFunds,
    private val declarations: DividendDeclarationStore,
    private val rules: DividendRules,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /** Declares the dividend of [appropriationId] at [rates], and has it computed. */
    fun declare(
        actor: ShareActor,
        appropriationId: UUID,
        rates: List<DividendRate>,
    ): DividendDeclaration {
        requirePrepare(actor)
        rules.requireRates(actor.organisationId, rates)
        val source =
            appropriated.claim(actor.organisationId, appropriationId, DIVIDEND)
                ?: notAppropriated()
        val terms = rules.termsFor(actor.organisationId, source.yearEndDate)
        val draft =
            try {
                declarations.insert(actor.organisationId, appropriationId, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = DividendErrors.ALREADY_DECLARED,
                    safeDetail = "This appropriation already has a dividend.",
                    cause = ex,
                )
            }
        declarations.replaceRates(draft, rates, actor.actorId)
        return requested(ShareAuditActions.DIVIDEND_DECLARE, actor, draft)
    }

    /** Makes [rates] the rates of the draft [declarationId], and has it computed again. */
    fun setRates(
        actor: ShareActor,
        declarationId: UUID,
        rates: List<DividendRate>,
    ): DividendDeclaration {
        requirePrepare(actor)
        rules.requireRates(actor.organisationId, rates)
        val (draft, terms) = lockDraft(actor, declarationId)
        declarations.replaceRates(draft, rates, actor.actorId)
        return again(ShareAuditActions.DIVIDEND_SET_RATES, actor, draft, terms)
    }

    /** Computes the draft [declarationId] again, under the by-laws and on the balances of now. */
    fun recompute(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration {
        requirePrepare(actor)
        val (draft, terms) = lockDraft(actor, declarationId)
        return again(ShareAuditActions.DIVIDEND_RECOMPUTE, actor, draft, terms)
    }

    /** Gives up the draft [declarationId], which frees its appropriation. */
    fun cancel(
        actor: ShareActor,
        declarationId: UUID,
    ): DividendDeclaration {
        requirePrepare(actor)
        val draft = draft(actor, declarationId, forUpdate = true)
        val cancelled = declarations.cancel(draft, actor.actorId)
        audit(ShareAuditActions.DIVIDEND_CANCEL, actor, cancelled)
        return cancelled
    }

    /** Reads the draft for its appropriation, locks that, then locks the draft. */
    private fun lockDraft(
        actor: ShareActor,
        declarationId: UUID,
    ): Pair<DividendDeclaration, DividendTerms> {
        val seen = draft(actor, declarationId, forUpdate = false)
        val source =
            appropriated.lock(actor.organisationId, seen.appropriationId, DIVIDEND)
                ?: notAppropriated()
        val terms = rules.termsFor(actor.organisationId, source.yearEndDate)
        return draft(actor, declarationId, forUpdate = true) to terms
    }

    private fun draft(
        actor: ShareActor,
        declarationId: UUID,
        forUpdate: Boolean,
    ): DividendDeclaration {
        val found =
            declarations.find(actor.organisationId, declarationId, forUpdate)
                ?: throw ResourceNotFoundException()
        if (found.status != DividendDeclarationStatus.DRAFT) {
            conflict(DividendErrors.NOT_DRAFT, "The dividend is no longer a draft.")
        }
        return found
    }

    private fun notAppropriated(): Nothing =
        conflict(
            DividendErrors.NOT_APPROPRIATED,
            "No posted appropriation of this id sets money aside for a dividend.",
        )

    private fun again(
        action: String,
        actor: ShareActor,
        draft: DividendDeclaration,
        terms: DividendTerms,
    ): DividendDeclaration =
        requested(action, actor, declarations.requestRun(draft, terms, actor.actorId))

    private fun requested(
        action: String,
        actor: ShareActor,
        draft: DividendDeclaration,
    ): DividendDeclaration {
        events.publish(
            DividendComputationRequested(draft.organisationId, draft.id, draft.requestedRun),
        )
        audit(action, actor, draft)
        return draft
    }

    private fun audit(
        action: String,
        actor: ShareActor,
        declaration: DividendDeclaration,
    ) = auditService.record(ShareAuditCommands.dividend(action, actor.actorId, declaration))

    private fun requirePrepare(actor: ShareActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            SharePermissions.DIVIDEND_PREPARE,
        )
}
