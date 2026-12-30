package com.finaxis.platform.lending.application.capital

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingApprovalAct
import com.finaxis.platform.lending.application.LendingChangeRecorder
import com.finaxis.platform.lending.application.LendingDecisions
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.fitsText
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanAmounts
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The society's core capital, which limits what one member may borrow (#606, ADR 0069 N5). One
 * person states the figure of a date and another approves it; the one in force is the approved
 * figure of the latest date.
 */
@Service
class CoreCapitalService(
    private val guard: LendingPermissionGuard,
    private val figures: CoreCapitalStore,
    private val tenants: LendingTenantLookup,
    private val decisions: LendingDecisions,
    private val changes: LendingChangeRecorder,
) {
    /** States a figure, which waits for a second person. */
    @Transactional
    fun propose(
        actor: LendingActor,
        terms: CoreCapitalTerms,
    ): CoreCapitalFigure {
        require(actor, LendingPermissions.CORE_CAPITAL_PROPOSE)
        requireAdmissible(actor.organisationId, terms)
        val figure =
            try {
                figures.insert(actor.organisationId, terms, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LendingErrors.PENDING_EXISTS,
                    "A core capital figure already waits for a decision.",
                    ex,
                )
            }
        changes.proposed(
            LendingAuditActions.CORE_CAPITAL_PROPOSE,
            actor.actorId,
            figure,
            TABLE,
            mapOf(
                "as_of" to terms.asOf,
                "amount" to terms.amount,
                "source_note" to terms.sourceNote,
            ),
        )
        return figure
    }

    /** Approves a figure another person stated, in the place of the one of the same date. */
    @Transactional
    fun approve(
        actor: LendingActor,
        figureId: UUID,
    ): CoreCapitalFigure {
        require(actor, LendingPermissions.CORE_CAPITAL_APPROVE)
        val pending = lockPending(actor, figureId)
        val action = LendingAuditActions.CORE_CAPITAL_APPROVE
        decisions.requireApprover(actor, pending, LendingApprovalAct.CORE_CAPITAL, action)
        figures.lockApproved(actor.organisationId, pending.terms.asOf)?.let { earlier ->
            check(figures.supersede(earlier, actor.actorId)) { "The figure was not superseded." }
            changes.superseded(actor.actorId, readBack(earlier), TABLE)
        }
        return decide(actor, pending, DecisionStatus.APPROVED, action)
    }

    /** Rejects a figure another person stated, with a reason. */
    @Transactional
    fun reject(
        actor: LendingActor,
        figureId: UUID,
        reason: String?,
    ): CoreCapitalFigure {
        require(actor, LendingPermissions.CORE_CAPITAL_APPROVE)
        val stated = requireReason(reason)
        val pending = lockPending(actor, figureId)
        val action = LendingAuditActions.CORE_CAPITAL_REJECT
        decisions.requireRejecter(actor, pending, action)
        return decide(actor, pending, DecisionStatus.REJECTED, action, stated)
    }

    /** Withdraws a figure; only its proposer may. */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        figureId: UUID,
    ): CoreCapitalFigure {
        require(actor, LendingPermissions.CORE_CAPITAL_PROPOSE)
        val pending = lockPending(actor, figureId)
        val action = LendingAuditActions.CORE_CAPITAL_WITHDRAW
        decisions.requireProposer(actor, pending, action)
        return decide(actor, pending, DecisionStatus.WITHDRAWN, action)
    }

    /** One figure of any status; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: LendingActor,
        figureId: UUID,
    ): CoreCapitalFigure {
        require(actor, LendingPermissions.CORE_CAPITAL_VIEW)
        return figures.find(actor.organisationId, figureId) ?: throw ResourceNotFoundException()
    }

    /** A page of figures, the latest date first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: LendingActor,
        status: DecisionStatus?,
        page: Int,
        size: Int,
    ): LendingPage<CoreCapitalFigure> {
        require(actor, LendingPermissions.CORE_CAPITAL_VIEW)
        requireValidPage(page, size)
        return figures.list(actor.organisationId, status, page, size)
    }

    private fun requireAdmissible(
        organisationId: UUID,
        terms: CoreCapitalTerms,
    ) {
        if (terms.asOf.isAfter(tenants.requireBusinessDate(organisationId))) {
            invalid(
                LendingErrors.AS_OF_IN_FUTURE,
                "The figure is one of the business date or an earlier day.",
                "as_of",
            )
        }
        val currency = checkNotNull(tenants.functionalCurrency(organisationId))
        if (terms.amount.signum() == 0 || !LoanAmounts.fits(terms.amount, currency)) {
            invalid(
                LendingErrors.FIELD_INVALID,
                "The amount is above zero, in the organisation's currency.",
                "amount",
            )
        }
        if (!fitsText(terms.sourceNote, MAX_NOTE_LENGTH)) {
            invalid(LendingErrors.FIELD_INVALID, "The note is 1 to 500 characters.", "source_note")
        }
    }

    private fun lockPending(
        actor: LendingActor,
        figureId: UUID,
    ): CoreCapitalFigure {
        val figure =
            figures.find(actor.organisationId, figureId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        decisions.requirePending(figure)
        return figure
    }

    private fun decide(
        actor: LendingActor,
        figure: CoreCapitalFigure,
        to: DecisionStatus,
        action: String,
        reason: String? = null,
    ): CoreCapitalFigure {
        check(figures.decide(figure, to, actor.actorId, reason)) {
            "The locked pending figure was not decided."
        }
        val after = readBack(figure)
        changes.decided(action, actor.actorId, after, TABLE)
        return after
    }

    private fun readBack(figure: CoreCapitalFigure): CoreCapitalFigure =
        checkNotNull(figures.find(figure.organisationId, figure.id))

    private fun require(
        actor: LendingActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private companion object {
        const val TABLE = "core_capital_figure"
        const val MAX_NOTE_LENGTH = 500
    }
}
