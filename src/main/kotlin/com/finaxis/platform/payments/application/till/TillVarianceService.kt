package com.finaxis.platform.payments.application.till

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.TillVarianceSwitch
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.unseen
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Approves the excess or shortage of a counted till and posts it (#574, ADR 0067 M10), on the
 * business date of the approval. Another person than the one who holds the till approves, unless
 * the tenant switched that off (ADR 0066). A count that is wrong is not rejected here: the person
 * who made it counts again.
 *
 * Locks: the session, the till, the business date. It joins the route's posting transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // The collaborators of one act; each is used directly.
class TillVarianceService(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val tills: TillStore,
    private val sessions: TillSessionStore,
    private val cash: TillCash,
    private val switches: MakerCheckerSwitches,
    private val secondPerson: TillVarianceSwitch,
    private val auditService: AuditService,
) {
    /** Approves the difference of [sessionId]: the till then holds what was counted. */
    fun approve(
        actor: PaymentActor,
        sessionId: UUID,
    ): TillSession {
        val held = lock(actor, sessionId)
        val (till, session) = held
        val count = session.count
        val variance =
            count?.variance?.takeIf { it.status == TillVarianceStatus.PENDING }
                ?: conflict(PaymentErrors.VARIANCE_NOT_PENDING, "No difference waits here.")
        if (session.tellerUserId == actor.actorId &&
            switches.requiresSecondPerson(actor.organisationId, secondPerson)
        ) {
            denySelfDecision(actor, held)
        }
        if (till.cashBalance.compareTo(count.expected) != 0) {
            conflict(PaymentErrors.COUNT_OUTDATED, "Cash moved since the till was counted.")
        }
        tenants.lockOpenBusinessDate(actor.organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")
        val journalId = cash.settle(held, variance, actor.actorId)
        val after = sessions.approveVariance(session, journalId, actor.actorId)
        auditService.record(command(actor, HeldTill(till, after)))
        return after
    }

    private fun lock(
        actor: PaymentActor,
        sessionId: UUID,
    ): HeldTill {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                PaymentPermissions.SESSION_SUPERVISE,
            )
        val session =
            sessions.find(actor.organisationId, sessionId, forUpdate = true)
                ?: throw unseen(visibility)
        val till = tills.lock(actor.organisationId, setOf(session.tillId)).single()
        if (!visibility.covers(till.branchId)) throw unseen(visibility)
        return HeldTill(till, session)
    }

    private fun denySelfDecision(
        actor: PaymentActor,
        held: HeldTill,
    ): Nothing {
        val code = PaymentErrors.VARIANCE_SELF_DECISION
        auditService.recordIndependently(command(actor, held, code))
        throw ForbiddenOperationException(
            code = code,
            safeDetail = "Another person approves the difference of the till you hold.",
        )
    }

    private fun command(
        actor: PaymentActor,
        held: HeldTill,
        refusalCode: String? = null,
    ) = PaymentAuditCommands.session(
        PaymentAuditActions.VARIANCE_APPROVE,
        actor.actorId,
        held.till,
        held.session,
        refusalCode,
    )
}
